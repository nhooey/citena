(ns citena.cli-scope
  "Pure, deterministic, regex-free stdout projection selectors (`columns`,
  `json_pointer`, `border_section`) for mounted `local_cli` snapshots."
  (:require
   [cheshire.factory :as json-factory]
   [cheshire.parse :as json-parse]
   [citena.hash :as hash]
   [citena.markdown :as markdown]
   [citena.result :as result]
   [clojure.string :as string])
  (:import
   (com.fasterxml.jackson.core JsonFactory JsonParser)))

(defn- normalize-line-endings
  [^String text]
  (-> (or text "")
      (string/replace "\r\n" "\n")
      (string/replace "\r" "\n")))

(defn- ascii-blank-line?
  [^String line]
  (let [n (.length line)]
    (loop [i 0]
      (if (< i n)
        (let [ch (.charAt line i)]
          (if (or (= ch \space) (= ch \tab))
            (recur (inc i))
            false))
        true))))

(defn- split-ascii-whitespace
  "Splits a line on maximal runs of ASCII space (`0x20`) and horizontal tab
  (`0x09`), ignoring leading and trailing horizontal whitespace."
  [^String line]
  (let [n (.length line)]
    (loop [i 0
           tok-start -1
           acc (transient [])]
      (if (< i n)
        (let [ch (.charAt line i)
              ws? (or (= ch \space) (= ch \tab))]
          (cond
            (and ws? (neg? tok-start))
            (recur (inc i) -1 acc)

            ws?
            (recur (inc i) -1 (conj! acc (subs line tok-start i)))

            (neg? tok-start)
            (recur (inc i) i acc)

            :else
            (recur (inc i) tok-start acc)))
        (persistent! (if (neg? tok-start)
                       acc
                       (conj! acc (subs line tok-start n))))))))

(defn- split-literal-char
  "Splits `line` strictly on literal single-character delimiter `delim`,
  preserving empty cells without regex."
  [^String line ^Character delim]
  (let [n (.length line)
        target (.charValue delim)]
    (loop [i 0
           start 0
           acc (transient [])]
      (if (< i n)
        (if (= target (.charAt line i))
          (recur (inc i) (inc i) (conj! acc (subs line start i)))
          (recur (inc i) start acc))
        (persistent! (conj! acc (subs line start n)))))))

(defn- resolve-column-index
  [col-spec header-index header-dups path]
  (cond
    (and (integer? col-spec) (pos? col-spec))
    (result/ok (long col-spec))

    (and (string? col-spec) (pos? (count col-spec)))
    (cond
      (nil? header-index)
      (result/err :scope/missing-header-row
                  (str "Named column " (pr-str col-spec) " requires header_row")
                  path)

      (contains? header-dups col-spec)
      (result/err :scope/duplicate-header-column
                  (str "Header row contains duplicate column name " (pr-str col-spec))
                  path)

      (contains? header-index col-spec)
      (result/ok (get header-index col-spec))

      :else
      (result/err :scope/missing-header-column
                  (str "Named column " (pr-str col-spec) " not found in header row")
                  path))

    :else
    (result/err :scope/invalid-scope
                (str "Column selector must be a 1-based positive integer or non-empty header name: " (pr-str col-spec))
                path)))

(defn- build-header-lookup
  [header-cells]
  (reduce (fn [{:keys [index dups]} [zero-idx cell]]
            (let [one-idx (inc zero-idx)]
              (if (contains? index cell)
                {:index index :dups (conj dups cell)}
                {:index (assoc index cell one-idx) :dups dups})))
          {:index {} :dups #{}}
          (map-indexed vector header-cells)))

(defn project-columns
  "Deterministically projects tabular CLI stdout by 1-based column indices or
  named header columns using explicit `:whitespace` or literal single-character
  `:delimiter`, optional `:header_row`, optional `:key_column`/`:row_key`
  filtering, and canonical `:space` (default) or `:tab` joining."
  [^String text {:keys [delimiter columns header_row key_column row_key join]}]
  (let [ws-mode? (or (= :whitespace delimiter) (= "whitespace" delimiter))
        char-delim (when (and (string? delimiter) (= 1 (count delimiter)))
                     (.charAt ^String delimiter 0))
        join-kw (cond
                  (nil? join) :space
                  (keyword? join) join
                  (string? join) (keyword join)
                  :else join)
        has-key-col? (some? key_column)
        has-row-key? (some? row_key)]
    (cond
      (and (not ws-mode?) (nil? char-delim))
      (result/err :scope/invalid-scope
                  "columns output_scope requires :delimiter to be :whitespace or a single character"
                  [:output_scope :delimiter])

      (not (and (vector? columns) (seq columns)))
      (result/err :scope/invalid-scope
                  "columns output_scope requires a non-empty :columns vector"
                  [:output_scope :columns])

      (not (contains? #{:space :tab} join-kw))
      (result/err :scope/invalid-scope
                  (str "columns output_scope :join must be :space or :tab, got " (pr-str join))
                  [:output_scope :join])

      (not= has-key-col? has-row-key?)
      (result/err :scope/invalid-scope
                  "columns output_scope requires :key_column and :row_key to be either both present or both omitted"
                  [:output_scope])

      (and has-row-key? (not (and (string? row_key) (pos? (count row_key)))))
      (result/err :scope/invalid-scope
                  "columns output_scope :row_key must be a non-empty string"
                  [:output_scope :row_key])

      (and (some? header_row)
           (not (boolean? header_row))
           (not (and (integer? header_row) (pos? header_row))))
      (result/err :scope/invalid-scope
                  "columns output_scope :header_row must be a boolean or 1-based positive integer"
                  [:output_scope :header_row])

      :else
      (let [normalized (normalize-line-endings text)
            raw-lines (string/split normalized #"\n" -1)
            lines (if ws-mode?
                    (into [] (remove ascii-blank-line?) raw-lines)
                    (into [] (remove empty?) raw-lines))
            split-row (if ws-mode?
                        split-ascii-whitespace
                        #(split-literal-char % char-delim))
            header-idx (cond
                         (true? header_row) 1
                         (and (integer? header_row) (pos? header_row)) (long header_row)
                         :else nil)]
        (if (and (some? header-idx) (> header-idx (count lines)))
          (result/err :scope/missing-header-row
                      (str "Header row " header-idx " out of range (only " (count lines) " non-empty line(s))")
                      [:output_scope :header_row])
          (let [{:keys [index dups]} (if (some? header-idx)
                                       (build-header-lookup (split-row (nth lines (dec header-idx))))
                                       {:index nil :dups #{}})
                data-lines (if (some? header-idx)
                             (subvec lines header-idx)
                             lines)
                cols-res (result/collect
                          (map-indexed
                           (fn [i c]
                             (resolve-column-index c index dups [:output_scope :columns i]))
                           columns))
                key-res (if has-key-col?
                          (resolve-column-index key_column index dups [:output_scope :key_column])
                          (result/ok nil))]
            (result/bind
             cols-res
             (fn [col-indices]
               (result/bind
                key-res
                (fn [key-idx]
                  (if (empty? data-lines)
                    (result/err :scope/empty-projection
                                "columns output_scope found no data rows to project"
                                [:output_scope])
                    (let [rows (mapv split-row data-lines)
                          filtered-res
                          (if (nil? key-idx)
                            (result/ok rows)
                            (loop [idx 0
                                   matched (transient [])]
                              (if (< idx (count rows))
                                (let [cells (nth rows idx)]
                                  (if (> key-idx (count cells))
                                    (result/err :scope/column-out-of-range
                                                (str "key_column " key-idx " out of range for row " (inc idx)
                                                     " (row has " (count cells) " column(s))")
                                                [:output_scope :key_column])
                                    (recur (inc idx)
                                           (if (= row_key (nth cells (dec key-idx)))
                                             (conj! matched cells)
                                             matched))))
                                (let [res-rows (persistent! matched)]
                                  (if (empty? res-rows)
                                    (result/err :scope/row-not-found
                                                (str "No row matched row_key " (pr-str row_key)
                                                     " in key_column " (pr-str key_column))
                                                [:output_scope :row_key])
                                    (result/ok res-rows))))))]
                      (result/bind
                       filtered-res
                       (fn [retained-rows]
                         (let [out-sep (if (= :tab join-kw) "\t" " ")]
                           (loop [r-idx 0
                                  emitted (transient [])]
                             (if (< r-idx (count retained-rows))
                               (let [cells (nth retained-rows r-idx)
                                     bad-col (some #(when (> % (count cells)) %) col-indices)]
                                 (if (some? bad-col)
                                   (result/err :scope/column-out-of-range
                                               (str "Column index " bad-col " out of range for row " (inc r-idx)
                                                    " (row has " (count cells) " column(s))")
                                               [:output_scope :columns])
                                   (let [selected (mapv #(nth cells (dec %)) col-indices)]
                                     (recur (inc r-idx)
                                            (conj! emitted (string/join out-sep selected))))))
                               (result/ok (string/join "\n" (persistent! emitted))))))))))))))))))))

(defn- unescape-json-pointer-token
  [^String raw-token]
  (let [n (.length raw-token)
        sb (StringBuilder. n)]
    (loop [i 0]
      (if (< i n)
        (let [ch (.charAt raw-token i)]
          (if (= ch \~)
            (if (< (inc i) n)
              (case (.charAt raw-token (inc i))
                \0 (do (.append sb \~) (recur (+ i 2)))
                \1 (do (.append sb \/) (recur (+ i 2)))
                (result/err :scope/invalid-json-pointer
                            (str "Invalid RFC 6901 escape sequence in JSON Pointer token: " (pr-str raw-token))
                            [:output_scope :pointer]))
              (result/err :scope/invalid-json-pointer
                          (str "Trailing '~' in JSON Pointer token: " (pr-str raw-token))
                          [:output_scope :pointer]))
            (do (.append sb ch) (recur (inc i)))))
        (result/ok (.toString sb))))))

(defn parse-json-pointer
  "Parses an RFC 6901 JSON Pointer string into a vector of unescaped reference
  tokens, returning a `citena.result`."
  [pointer]
  (cond
    (not (string? pointer))
    (result/err :scope/invalid-json-pointer
                "JSON Pointer must be a string"
                [:output_scope :pointer])

    (empty? pointer)
    (result/ok [])

    (not (string/starts-with? pointer "/"))
    (result/err :scope/invalid-json-pointer
                (str "Non-empty RFC 6901 JSON Pointer must start with '/': " (pr-str pointer))
                [:output_scope :pointer])

    :else
    (result/collect
     (map unescape-json-pointer-token
          (string/split (subs pointer 1) #"/" -1)))))

(defn- parse-rfc6901-array-index
  [^String tok]
  (cond
    (= "0" tok) 0
    (and (pos? (.length tok))
         (not= \0 (.charAt tok 0))
         (every? #(<= (int \0) (int %) (int \9)) tok))
    (try
      (Long/parseLong tok)
      (catch NumberFormatException _ nil))
    :else nil))

(defn resolve-json-pointer
  "Resolves parsed RFC 6901 `tokens` against decoded JSON `data` (with exact
  string map keys), returning a `citena.result`."
  [data tokens]
  (loop [cur data
         rem-tokens tokens
         traversed []]
    (if-let [tok (first rem-tokens)]
      (cond
        (map? cur)
        (if (contains? cur tok)
          (recur (get cur tok) (rest rem-tokens) (conj traversed tok))
          (result/err :scope/json-pointer-not-found
                      (str "JSON Pointer key not found: " (pr-str tok))
                      [:output_scope :pointer]))

        (vector? cur)
        (let [idx (parse-rfc6901-array-index tok)]
          (if (and (some? idx) (< idx (count cur)))
            (recur (nth cur idx) (rest rem-tokens) (conj traversed idx))
            (result/err :scope/json-pointer-not-found
                        (str "JSON Pointer array index invalid or out of range: " (pr-str tok))
                        [:output_scope :pointer])))

        :else
        (result/err :scope/json-pointer-not-found
                    (str "Cannot traverse JSON Pointer token " (pr-str tok) " into scalar value")
                    [:output_scope :pointer]))
      (result/ok cur))))

(defn- parse-json-strict
  [^String text]
  (if (or (nil? text) (string/blank? text))
    (result/err :scope/invalid-json
                "JSON stdout is empty or blank for json_pointer output_scope"
                [:output_scope])
    (try
      (let [^JsonFactory factory (or json-factory/*json-factory* json-factory/json-factory)]
        (with-open [^JsonParser jp (.createParser factory text)]
          (let [val (json-parse/parse jp false nil nil)]
            (if (some? (.nextToken jp))
              (result/err :scope/invalid-json
                          "Trailing tokens found after root JSON value in json_pointer output_scope"
                          [:output_scope])
              (result/ok val)))))
      (catch Exception ex
        (result/err :scope/invalid-json
                    (str "Failed to parse JSON stdout for json_pointer output_scope: "
                         (.getMessage ex))
                    [:output_scope])))))

(defn project-json-pointer
  "Decodes UTF-8 JSON stdout strictly as a single JSON value, resolves RFC 6901
  `:pointer`, and serializes the selected value via RFC 8785 JCS
  (`citena.hash/canonical-json`)."
  [^String text {:keys [pointer]}]
  (result/bind
   (parse-json-pointer pointer)
   (fn [tokens]
     (result/bind
      (parse-json-strict text)
      (fn [parsed]
        (result/map-ok
         (resolve-json-pointer parsed tokens)
         hash/canonical-json))))))

(defn- find-all-indices
  [^String haystack ^String needle]
  (if (empty? needle)
    []
    (loop [pos (int 0)
           acc []]
      (let [hit (.indexOf haystack needle pos)]
        (if (neg? hit)
          acc
          (recur (inc hit) (conj acc hit)))))))

(defn- prefix-matches?
  [^String text start-idx ^String prefix]
  (if (empty? prefix)
    true
    (and (>= start-idx (.length prefix))
         (= prefix (subs text (- start-idx (.length prefix)) start-idx)))))

(defn- suffix-matches?
  [^String text end-idx ^String suffix]
  (if (empty? suffix)
    true
    (and (<= (+ end-idx (.length suffix)) (.length text))
         (= suffix (subs text end-idx (+ end-idx (.length suffix)))))))

(defn project-border-section
  "Extracts the UTF-8 substring bounded by literal `:start` and `:end` markers
  (with optional `:prefix`, `:suffix`, and 1-based `:occurrence`) after CRLF/CR
  normalization, matching `BorderSpan` deterministic semantics."
  [^String text {:keys [start end prefix suffix occurrence]}]
  (cond
    (or (not (string? start)) (empty? start)
        (not (string? end)) (empty? end))
    (result/err :scope/invalid-scope
                "border_section output_scope requires non-empty :start and :end strings"
                [:output_scope])

    (and (some? occurrence) (not (and (integer? occurrence) (pos? occurrence))))
    (result/err :scope/invalid-scope
                "border_section output_scope :occurrence must be a 1-based positive integer"
                [:output_scope :occurrence])

    :else
    (let [normalized (normalize-line-endings text)
          start-hits (find-all-indices normalized start)
          slen (.length ^String start)
          elen (.length ^String end)
          unbordered
          (into []
                (keep (fn [s-pos]
                        (let [after-start (+ s-pos slen)
                              e-pos (.indexOf ^String normalized ^String end (int after-start))]
                          (when (not (neg? e-pos))
                            {:start s-pos
                             :end (+ e-pos elen)}))))
                start-hits)
          filtered
          (into []
                (keep (fn [{:keys [start end]}]
                        (when (and (prefix-matches? normalized start prefix)
                                   (suffix-matches? normalized end suffix))
                          (subs normalized start end))))
                unbordered)]
      (cond
        (empty? filtered)
        (if (pos? (count unbordered))
          (result/err :scope/border-mismatch
                      "border_section start/end markers existed but did not satisfy prefix/suffix borders"
                      [:output_scope])
          (result/err :scope/missing-border
                      "border_section start/end markers not found in CLI stdout"
                      [:output_scope]))

        (some? occurrence)
        (if (<= 1 occurrence (count filtered))
          (result/ok (nth filtered (dec occurrence)))
          (result/err :scope/missing-border
                      (str "border_section occurrence " occurrence " out of range (found " (count filtered) ")")
                      [:output_scope :occurrence]))

        (> (count filtered) 1)
        (result/err :scope/ambiguous-border
                    (str "border_section matched " (count filtered)
                         " occurrences; specify :occurrence or tighter borders")
                    [:output_scope])

        :else
        (result/ok (first filtered))))))

(defn- valid-column-selector?
  [c]
  (or (and (integer? c) (pos? c))
      (and (string? c) (pos? (count c)))))

(defn validate-output-scope
  "Validates the structural shape of an `output_scope` specification (`:columns`,
  `:json_pointer`, or `:border_section`) without parsing or projecting bytes."
  [output-scope]
  (cond
    (nil? output-scope)
    (result/ok nil)

    (not (map? output-scope))
    (result/err :scope/invalid-scope "output_scope must be a map" [:output_scope])

    :else
    (let [kind (let [k (:kind output-scope)]
                 (if (string? k) (keyword k) k))]
      (case kind
        :columns
        (let [{:keys [delimiter columns header_row key_column row_key join]} output-scope
              ws-mode? (or (= :whitespace delimiter) (= "whitespace" delimiter))
              char-delim? (and (string? delimiter) (= 1 (count delimiter)))
              join-kw (cond
                        (nil? join) :space
                        (keyword? join) join
                        (string? join) (keyword join)
                        :else join)
              has-key-col? (some? key_column)
              has-row-key? (some? row_key)
              has-header? (or (true? header_row)
                              (and (integer? header_row) (pos? header_row)))]
          (cond
            (and (not ws-mode?) (not char-delim?))
            (result/err :scope/invalid-scope
                        "columns output_scope requires :delimiter to be :whitespace or a single character"
                        [:output_scope :delimiter])

            (not (and (vector? columns) (seq columns) (every? valid-column-selector? columns)))
            (result/err :scope/invalid-scope
                        "columns output_scope requires a non-empty :columns vector of 1-based integers or header names"
                        [:output_scope :columns])

            (not (contains? #{:space :tab} join-kw))
            (result/err :scope/invalid-scope
                        (str "columns output_scope :join must be :space or :tab, got " (pr-str join))
                        [:output_scope :join])

            (not= has-key-col? has-row-key?)
            (result/err :scope/invalid-scope
                        "columns output_scope requires :key_column and :row_key to be either both present or both omitted"
                        [:output_scope])

            (and has-key-col? (not (valid-column-selector? key_column)))
            (result/err :scope/invalid-scope
                        "columns output_scope :key_column must be a 1-based positive integer or non-empty header name"
                        [:output_scope :key_column])

            (and has-row-key? (not (and (string? row_key) (pos? (count row_key)))))
            (result/err :scope/invalid-scope
                        "columns output_scope :row_key must be a non-empty string"
                        [:output_scope :row_key])

            (and (some? header_row)
                 (not (boolean? header_row))
                 (not (and (integer? header_row) (pos? header_row))))
            (result/err :scope/invalid-scope
                        "columns output_scope :header_row must be a boolean or 1-based positive integer"
                        [:output_scope :header_row])

            (and (or (some string? columns) (string? key_column))
                 (not has-header?))
            (result/err :scope/missing-header-row
                        "columns output_scope with named columns requires header_row"
                        [:output_scope :header_row])

            :else
            (result/ok output-scope)))

        :json_pointer
        (result/map-ok (parse-json-pointer (:pointer output-scope))
                       (constantly output-scope))

        :border_section
        (let [{:keys [start end prefix suffix occurrence]} output-scope]
          (cond
            (or (not (string? start)) (empty? start)
                (not (string? end)) (empty? end))
            (result/err :scope/invalid-scope
                        "border_section output_scope requires non-empty :start and :end strings"
                        [:output_scope])

            (and (some? prefix) (not (string? prefix)))
            (result/err :scope/invalid-scope
                        "border_section output_scope :prefix must be a string"
                        [:output_scope :prefix])

            (and (some? suffix) (not (string? suffix)))
            (result/err :scope/invalid-scope
                        "border_section output_scope :suffix must be a string"
                        [:output_scope :suffix])

            (and (some? occurrence) (not (and (integer? occurrence) (pos? occurrence))))
            (result/err :scope/invalid-scope
                        "border_section output_scope :occurrence must be a 1-based positive integer"
                        [:output_scope :occurrence])

            :else
            (result/ok output-scope)))

        (result/err :scope/invalid-scope
                    (str "Unsupported output_scope kind: " (pr-str (:kind output-scope)))
                    [:output_scope :kind])))))

(defn project-bytes
  "Projects raw UTF-8 CLI stdout `doc-input` (byte array or string) through
  `output-scope`, returning `{:ok true :value {:text projected :kind kind}}` or
  a structured `:scope/*` `citena.result` error."
  [doc-input output-scope]
  (if-not (map? output-scope)
    (result/err :scope/invalid-scope "output_scope must be a map" [:output_scope])
    (result/bind
     (markdown/->utf8-bytes doc-input)
     (fn [^bytes raw-bytes]
       (result/bind
        (markdown/decode-utf8 raw-bytes)
        (fn [^String text]
          (let [kind (let [k (:kind output-scope)]
                       (if (string? k) (keyword k) k))
                proj-res (case kind
                           :columns (project-columns text output-scope)
                           :json_pointer (project-json-pointer text output-scope)
                           :border_section (project-border-section text output-scope)
                           (result/err :scope/invalid-scope
                                       (str "Unsupported output_scope kind: " (pr-str (:kind output-scope)))
                                       [:output_scope :kind]))]
            (result/map-ok proj-res
                           (fn [projected]
                             {:text projected
                              :kind kind})))))))))
