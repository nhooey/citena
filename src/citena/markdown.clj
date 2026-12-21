(ns citena.markdown
  "Pure Markdown AST adapter seam, canonical UTF-8 byte helpers, heading
  slugification, and container-slicing utilities.

  Downstream namespaces depend only on the canonical UTF-8 container values
  returned through this interface rather than concrete parser classes."
  (:require
   [citena.defaults :as defaults]
   [citena.result :as result]
   [citena.utf8 :as utf8])
  (:import
   (java.io ByteArrayOutputStream)
   (java.nio.charset StandardCharsets)
   (java.text Normalizer Normalizer$Form)
   (java.util Arrays Locale)))

(defprotocol MarkdownParser
  "Protocol implemented by concrete Markdown AST adapters."
  (parse-containers [adapter input]
    "Parses `input` (UTF-8 byte array or string) into canonical container maps
    wrapped in a `citena.result` envelope.")
  (extract-headings [adapter input]
    "Extracts top-level ATX and Setext heading metadata wrapped in a
    `citena.result` envelope.")
  (render-plain-text [adapter input]
    "Renders `input` using the normative cross-language AST plain-text walker
    wrapped in a `citena.result` envelope."))

(def container-kinds
  "Logical Markdown AST container kinds supported in Phase 1."
  #{:heading_section :paragraph :list_item :blockquote :fenced_code :table})

(defn ->utf8-bytes
  "Converts a UTF-8 `String` or `byte[]` into a `byte[]` wrapped in a
  `citena.result` envelope."
  [input]
  (cond
    (bytes? input) (result/ok input)
    (string? input) (result/ok (.getBytes ^String input StandardCharsets/UTF_8))
    :else (result/err :markdown/invalid-input
                      "Markdown input must be a UTF-8 string or byte array")))

(defn decode-utf8
  "Strictly decodes `raw-bytes` as UTF-8 (rejecting malformed sequences) and
  enforces `limits.max_file_bytes` from shipped defaults unless overridden."
  ([raw-bytes]
   (decode-utf8 raw-bytes {}))
  ([^bytes raw-bytes {:keys [max-file-bytes]
                      :or {max-file-bytes (:max_file_bytes (defaults/section :limits))}}]
   (if (and (some? max-file-bytes) (> (alength raw-bytes) (long max-file-bytes)))
     (result/err :markdown/file-too-large
                 (str "Input exceeds max_file_bytes limit of " max-file-bytes))
     (utf8/decode-strict raw-bytes {:error-code :markdown/invalid-utf8
                                    :error-prefix "Input is not valid UTF-8"}))))

(defn decode-input
  "Converts `input` (UTF-8 string or `byte[]`) into raw UTF-8 bytes and strictly
  decodes it under `opts`, returning `{:ok true :value {:raw-bytes :text}}`
  while preserving `:markdown/*` error codes and explicit-`nil`
  `:max-file-bytes` semantics."
  ([input]
   (decode-input input {}))
  ([input opts]
   (result/let-ok [^bytes raw-bytes (->utf8-bytes input)
                   ^String text (decode-utf8 raw-bytes opts)]
     (result/ok {:raw-bytes raw-bytes
                 :text text}))))

(defn space-or-tab-byte?
  "Returns true when byte `b` is an ASCII space (`0x20`) or horizontal tab (`0x09`)."
  [b]
  (or (== b 0x20) (== b 0x09)))

(defn line-ending-byte?
  "Returns true when byte `b` is an ASCII LF (`0x0A`) or CR (`0x0D`)."
  [b]
  (or (== b 0x0A) (== b 0x0D)))

(defn trim-container-bounds
  "Computes canonical `[start end]` UTF-8 byte offsets trimming trailing CR/LF
  and trailing inter-block blank separator lines (lines holding only ASCII space
  or tab bytes) without stripping trailing spaces from the last content line."
  [^bytes raw-bytes start end]
  (let [start (int start)]
    (loop [e (int end)]
      (cond
        (<= e start)
        [start start]

        (line-ending-byte? (aget raw-bytes (dec e)))
        (recur (dec e))

        :else
        ;; Check whether the current trailing line is completely blank
        ;; (only space/tab bytes since start or the preceding line terminator).
        (let [line-start (loop [i (dec e)]
                           (cond
                             (< i start) start
                             (line-ending-byte? (aget raw-bytes i)) (inc i)
                             :else (recur (dec i))))
              all-blank? (loop [i line-start]
                           (cond
                             (>= i e) true
                             (space-or-tab-byte? (aget raw-bytes i)) (recur (inc i))
                             :else false))]
          (if (and all-blank? (> line-start start))
            (recur line-start)
            (if all-blank?
              [start start]
              [start e])))))))

(defn slice-bytes
  "Returns a freshly copied `byte[]` slice of `raw-bytes` in `[start, end)`,
  or an empty `byte[]` when the range is empty or out of bounds."
  [^bytes raw-bytes start end]
  (let [s (int start)
        e (int end)
        n (alength raw-bytes)]
    (if (or (<= e s) (< s 0) (> e n))
      (byte-array 0)
      (Arrays/copyOfRange raw-bytes s e))))

(defn trim-container-bytes
  "Returns the canonically trimmed UTF-8 `byte[]` slice of `raw-bytes` in
  `[start, end)`."
  [^bytes raw-bytes start end]
  (let [[s e] (trim-container-bounds raw-bytes start end)]
    (slice-bytes raw-bytes s e)))

(defn replace-byte-ranges
  "Applies sorted, non-overlapping `{:byte-start s :byte-end e :replacement str-or-bytes}`
  edits onto UTF-8 `raw-bytes`, throwing `ex-info` on out-of-bounds, inverted,
  or overlapping ranges, and returning a freshly allocated `byte[]`."
  [^bytes raw-bytes edits]
  (let [out (ByteArrayOutputStream.)
        total (alength raw-bytes)
        sorted-edits (sort-by (juxt :byte-start :byte-end) edits)]
    (loop [cursor 0
           remaining sorted-edits]
      (if-let [{:keys [byte-start byte-end replacement]} (first remaining)]
        (let [s (int byte-start)
              e (int byte-end)]
          (when (or (< s 0) (< e s) (> e total) (< s cursor))
            (throw (ex-info "Invalid or overlapping byte range edit"
                            {:total total
                             :cursor cursor
                             :byte-start s
                             :byte-end e})))
          (let [rep-bytes (if (bytes? replacement)
                            ^bytes replacement
                            (.getBytes ^String (or replacement "") StandardCharsets/UTF_8))]
            (when (> s cursor)
              (.write out raw-bytes cursor (- s cursor)))
            (when (pos? (alength rep-bytes))
              (.write out rep-bytes 0 (alength rep-bytes)))
            (recur e (rest remaining))))
        (do
          (when (< cursor total)
            (.write out raw-bytes cursor (- total cursor)))
          (.toByteArray out))))))

(defn slugify-heading
  "Computes the canonical cross-language heading slug:
  1. Unicode NFKC normalization.
  2. Root-locale lowercasing.
  3. Collapse maximal non-alphanumeric code-point runs to `-`.
  4. Trim leading/trailing `-`, falling back to `\"section\"` when empty."
  [^String text]
  (let [normalized (.toLowerCase (Normalizer/normalize (or text "") Normalizer$Form/NFKC)
                                 Locale/ROOT)
        len (.length normalized)
        sb (StringBuilder.)]
    (loop [idx 0
           pending-dash? false]
      (if (< idx len)
        (let [cp (.codePointAt normalized idx)
              step (Character/charCount cp)]
          (if (Character/isLetterOrDigit cp)
            (do
              (when (and pending-dash? (pos? (.length sb)))
                (.append sb \-))
              (.appendCodePoint sb cp)
              (recur (+ idx step) false))
            (recur (+ idx step) (pos? (.length sb)))))
        (let [slug (.toString sb)]
          (if (empty? slug)
            "section"
            slug))))))

(defn- next-unique-slug
  [base used counts]
  (if-not (contains? used base)
    [base (conj used base) (assoc counts base 0)]
    (loop [n (inc (get counts base 0))]
      (let [candidate (str base "-" n)]
        (if (contains? used candidate)
          (recur (inc n))
          [candidate (conj used candidate) (assoc counts base n)])))))

(defn assign-heading-slugs
  "Assigns deterministic unique `:slug` and `:base-slug` keys to a sequence of
  heading maps holding `:text`, appending `-1`, `-2`, ... for duplicates and
  avoiding collisions with literal suffixed headings."
  [headings]
  (:headings
   (reduce (fn [{:keys [used counts headings]} heading]
             (let [base (slugify-heading (:text heading))
                   [slug used' counts'] (next-unique-slug base used counts)]
               {:used used'
                :counts counts'
                :headings (conj headings (assoc heading
                                                :base-slug base
                                                :slug slug))}))
           {:used #{}
            :counts {}
            :headings []}
           headings)))

(defn locate-container
  "Locates a single logical Markdown AST container inside parsed `containers`
  matching structural address `selector`, returning a `citena.result`."
  [containers {:keys [kind heading_path index lang occurrence] :as selector}]
  (cond
    (not (contains? container-kinds kind))
    (result/err :anchor/unsupported-container
                (str "Unsupported container kind: " (pr-str kind))
                [:container :kind])

    (and (= kind :heading_section) (empty? heading_path))
    (result/err :anchor/invalid-container
                "heading_section container requires a non-empty heading_path"
                [:container :heading_path])

    :else
    (let [query-path (when (some? heading_path)
                       (mapv slugify-heading heading_path))
          candidates
          (case kind
            :heading_section
            (if (some? occurrence)
              (filterv #(and (= :heading_section (:kind %))
                             (= query-path (:base-slug-path %)))
                       containers)
              (filterv #(and (= :heading_section (:kind %))
                             (= query-path (:heading-path %)))
                       containers))

            (let [of-kind (filterv #(= kind (:kind %)) containers)
                  by-heading (cond
                               (nil? query-path) of-kind
                               (empty? query-path) (filterv #(empty? (:heading-path %)) of-kind)
                               :else (filterv #(or (= query-path (:heading-path %))
                                                   (and (some? occurrence)
                                                        (= query-path (:base-slug-path %))))
                                              of-kind))
                  by-lang (if (and (= kind :fenced_code) (some? lang))
                            (filterv #(= lang (:lang %)) by-heading)
                            by-heading)]
              (if (some? index)
                (if (nil? query-path)
                  (if (and (integer? index) (<= 0 index) (< index (count by-lang)))
                    [(nth by-lang index)]
                    [])
                  (filterv #(= index (:index %)) by-lang))
                by-lang)))]
      (cond
        (empty? candidates)
        (result/err :anchor/missing-container
                    (str "No container matched selector " (pr-str selector))
                    [:container])

        (some? occurrence)
        (if (and (integer? occurrence) (<= 1 occurrence (count candidates)))
          (result/ok (nth candidates (dec occurrence)))
          (result/err :anchor/missing-container
                      (str "Container occurrence " occurrence " out of range (found " (count candidates) ")")
                      [:container :occurrence]))

        (> (count candidates) 1)
        (result/err :anchor/ambiguous-container
                    (str "Container selector matched " (count candidates) " containers without occurrence index")
                    [:container])

        :else
        (result/ok (first candidates))))))
