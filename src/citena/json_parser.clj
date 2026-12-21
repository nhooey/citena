(ns citena.json-parser
  "Pure offline UTF-8 JSON parser, RFC 6901 JSON Pointer resolver, and RFC 8785
  JCS canonicalizer backing both `:citena/JsonPointerContainer` (`:json`) and
  `citena.cli-scope` `json_pointer` projections."
  (:require
   [cheshire.factory :as json-factory]
   [cheshire.parse :as json-parse]
   [citena.defaults :as defaults]
   [citena.hash :as hash]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.utf8 :as utf8]
   [clojure.string :as string])
  (:import
   (com.fasterxml.jackson.core JsonFactory JsonParser)
   (java.nio.charset StandardCharsets)))

(def ^:private default-error-opts
  {:invalid-pointer-code :anchor/invalid-container
   :not-found-code :anchor/missing-container
   :invalid-json-code :json/invalid-json
   :error-path [:container]})

(defn- resolve-error-opts
  [opts]
  (merge default-error-opts opts))

(defn ->utf8-bytes
  "Converts a UTF-8 `String` or `byte[]` into a `byte[]` wrapped in a
  `citena.result` envelope."
  [input]
  (cond
    (bytes? input) (result/ok input)
    (string? input) (result/ok (.getBytes ^String input StandardCharsets/UTF_8))
    :else (result/err :json/invalid-input
                      "JSON input must be a UTF-8 string or byte array")))

(defn decode-json-input
  "Converts `input` into raw UTF-8 bytes and strictly decodes it enforcing
  `limits.max_file_bytes`."
  ([input]
   (decode-json-input input {}))
  ([input {:keys [max-file-bytes]
           :or {max-file-bytes (:max_file_bytes (defaults/section :limits))}}]
   (result/let-ok [^bytes raw-bytes (->utf8-bytes input)
                   _ (if (and (some? max-file-bytes)
                              (> (alength raw-bytes) (long max-file-bytes)))
                       (result/err :json/file-too-large
                                   (str "Input exceeds max_file_bytes limit of " max-file-bytes))
                       (result/ok nil))
                   ^String text (utf8/decode-strict raw-bytes {:error-code :json/invalid-utf8
                                                               :error-prefix "Input is not valid UTF-8"})]
     (result/ok {:raw-bytes raw-bytes
                 :text text}))))

(defn escape-pointer-token
  "Escapes a single RFC 6901 JSON Pointer reference token (`~` -> `~0`, `/` -> `~1`)."
  [^String token]
  (-> token
      (string/replace "~" "~0")
      (string/replace "/" "~1")))

(defn parse-json-pointer
  "Parses an RFC 6901 JSON Pointer string into a vector of unescaped reference
  tokens, returning a `citena.result`."
  ([pointer]
   (parse-json-pointer pointer {}))
  ([pointer opts]
   (let [{:keys [invalid-pointer-code error-path]} (resolve-error-opts opts)
         ptr-path (conj (vec error-path) :pointer)]
     (cond
       (not (string? pointer))
       (result/err invalid-pointer-code
                   "JSON Pointer must be a string"
                   ptr-path)

       (empty? pointer)
       (result/ok [])

       (not (re-matches schema/rfc6901-pointer-re pointer))
       (result/err invalid-pointer-code
                   (str "Invalid RFC 6901 JSON Pointer: " (pr-str pointer))
                   ptr-path)

       :else
       (result/ok
        (mapv (fn [tok]
                (-> tok
                    (string/replace "~1" "/")
                    (string/replace "~0" "~")))
              (string/split (subs pointer 1) #"/" -1)))))))

(defn- parse-rfc6901-array-index
  [^String tok]
  (when (re-matches #"^(?:0|[1-9][0-9]*)$" tok)
    (try
      (Long/parseLong tok)
      (catch NumberFormatException _ nil))))

(defn resolve-json-pointer
  "Resolves parsed RFC 6901 `tokens` against decoded JSON `data` (with exact
  string map keys), returning a `citena.result`."
  ([data tokens]
   (resolve-json-pointer data tokens {}))
  ([data tokens opts]
   (let [{:keys [not-found-code error-path]} (resolve-error-opts opts)
         ptr-path (conj (vec error-path) :pointer)]
     (loop [cur data
            rem-tokens tokens]
       (if-let [tok (first rem-tokens)]
         (cond
           (map? cur)
           (if (contains? cur tok)
             (recur (get cur tok) (rest rem-tokens))
             (result/err not-found-code
                         (str "JSON Pointer key not found: " (pr-str tok))
                         ptr-path))

           (vector? cur)
           (let [idx (parse-rfc6901-array-index tok)]
             (if (and (some? idx) (< idx (count cur)))
               (recur (nth cur idx) (rest rem-tokens))
               (result/err not-found-code
                           (str "JSON Pointer array index invalid or out of range: " (pr-str tok))
                           ptr-path)))

           :else
           (result/err not-found-code
                       (str "Cannot traverse JSON Pointer token " (pr-str tok) " into scalar value")
                       ptr-path))
         (result/ok cur))))))

(defn- count-json-nodes-bounded
  [root max-nodes]
  (let [cap (when (some? max-nodes) (long max-nodes))]
    (loop [stack [root]
           total 0]
      (if-let [node (peek stack)]
        (let [next-total (inc total)]
          (if (and (some? cap) (> next-total cap))
            ::exceeded
            (cond
              (map? node)
              (recur (into (pop stack) (vals node)) next-total)

              (vector? node)
              (recur (into (pop stack) node) next-total)

              :else
              (recur (pop stack) next-total))))
        total))))

(defn parse-json-strict
  "Strictly parses a single UTF-8 JSON value (rejecting blank inputs, malformed
  JSON, trailing tokens, and optionally trees exceeding `:max-ast-nodes`)."
  ([^String text]
   (parse-json-strict text {}))
  ([^String text opts]
   (let [{:keys [invalid-json-code error-path max-ast-nodes]} (resolve-error-opts opts)]
     (if (or (nil? text) (string/blank? text))
       (result/err invalid-json-code
                   "JSON input is empty or blank"
                   error-path)
       (try
         (let [^JsonFactory factory (or json-factory/*json-factory* json-factory/json-factory)]
           (with-open [^JsonParser jp (.createParser factory text)]
             (let [val (json-parse/parse jp false nil nil)]
               (cond
                 (some? (.nextToken jp))
                 (result/err invalid-json-code
                             "Trailing tokens found after root JSON value"
                             error-path)

                 (and (some? max-ast-nodes)
                      (= ::exceeded (count-json-nodes-bounded val max-ast-nodes)))
                 (result/err :json/ast-too-large
                             (str "Parsed JSON exceeds max_ast_nodes limit of " max-ast-nodes)
                             error-path)

                 :else
                 (result/ok val)))))
         (catch Exception ex
           (result/err invalid-json-code
                       (str "Failed to parse JSON: " (.getMessage ex))
                       error-path)))))))

(defn project-json-pointer
  "Decodes UTF-8 JSON `text` strictly as a single JSON value, resolves RFC 6901
  `:pointer`, and serializes the selected value via RFC 8785 JCS
  (`citena.hash/canonical-json`)."
  ([^String text spec]
   (project-json-pointer text spec {}))
  ([^String text {:keys [pointer]} opts]
   (result/let-ok [tokens (parse-json-pointer pointer opts)
                   parsed (parse-json-strict text opts)
                   selected (resolve-json-pointer parsed tokens opts)]
     (result/ok (hash/canonical-json selected)))))

(defn validate-container-spec
  "Validates a `:json_pointer` container selector map."
  [{:keys [kind pointer] :as spec}]
  (cond
    (not (map? spec))
    (result/err :anchor/invalid-container "JSON container selector must be a map" [:container])

    (and (some? kind) (not= :json_pointer kind))
    (result/err :anchor/unsupported-container
                (str "Expected :json_pointer container kind, got " (pr-str kind))
                [:container :kind])

    :else
    (result/map-ok
     (parse-json-pointer pointer {:invalid-pointer-code :anchor/invalid-container
                                  :error-path [:container]})
     (fn [tokens]
       {:pointer pointer
        :tokens tokens}))))

(defn- value->rendered-text
  [v jcs-str]
  (if (string? v)
    v
    jcs-str))

(defn- make-container-node
  [pointer value raw-len]
  (let [jcs-str (hash/canonical-json value)
        jcs-bytes (.getBytes ^String jcs-str StandardCharsets/UTF_8)]
    {:kind :json_pointer
     :address {:kind :json_pointer
               :pointer pointer}
     :pointer pointer
     :byte-start 0
     :byte-end raw-len
     :raw-bytes jcs-bytes
     :text jcs-str
     :rendered-text (value->rendered-text value jcs-str)
     :normalization-mode :verbatim}))

(defn- collect-json-containers
  [root raw-len]
  (let [out (transient [])]
    (letfn [(walk [node ptr]
              (conj! out (make-container-node ptr node raw-len))
              (cond
                (map? node)
                (doseq [k (sort (keys node))]
                  (walk (get node k) (str ptr "/" (escape-pointer-token (str k)))))

                (vector? node)
                (doseq [[idx item] (map-indexed vector node)]
                  (walk item (str ptr "/" idx)))))]
      (walk root "")
      (persistent! out))))

(defn list-containers
  "Parses UTF-8 JSON `doc-input` offline and returns addressable `:json_pointer`
  containers in deterministic sorted-key pre-order."
  ([doc-input]
   (list-containers doc-input {}))
  ([doc-input opts]
   (let [lims (defaults/section :limits)
         max-bytes (if (contains? opts :max-file-bytes) (:max-file-bytes opts) (:max_file_bytes lims))
         max-nodes (if (contains? opts :max-ast-nodes) (:max-ast-nodes opts) (:max_ast_nodes lims))]
     (result/let-ok [{:keys [^bytes raw-bytes ^String text]}
                     (decode-json-input doc-input {:max-file-bytes max-bytes})
                     parsed (parse-json-strict text {:max-ast-nodes max-nodes})]
       (result/ok (collect-json-containers parsed (alength raw-bytes)))))))

(defn extract-container
  "Resolves a `:citena/JsonPointerContainer` selector against UTF-8 JSON
  `doc-input`, returning a canonical container map with RFC 8785 JCS
  `:raw-bytes` / `:text` and scalar-unwrapped or JCS `:rendered-text`."
  ([doc-input selector]
   (extract-container doc-input selector {}))
  ([doc-input selector opts]
   (let [lims (defaults/section :limits)
         max-bytes (if (contains? opts :max-file-bytes) (:max-file-bytes opts) (:max_file_bytes lims))
         max-nodes (if (contains? opts :max-ast-nodes) (:max-ast-nodes opts) (:max_ast_nodes lims))]
     (result/let-ok [{:keys [pointer tokens]} (validate-container-spec selector)
                     {:keys [^bytes raw-bytes ^String text]}
                     (decode-json-input doc-input {:max-file-bytes max-bytes})
                     parsed (parse-json-strict text {:max-ast-nodes max-nodes})
                     selected (resolve-json-pointer parsed tokens)]
       (result/ok (make-container-node pointer selected (alength raw-bytes)))))))

(defn render-plain-text
  "Renders plain text for a JSON document or optional `:json_pointer` selector
  (returning the raw string value for JSON strings, or RFC 8785 JCS otherwise)."
  ([doc-input]
   (render-plain-text doc-input nil {}))
  ([doc-input selector]
   (render-plain-text doc-input selector {}))
  ([doc-input selector opts]
   (let [eff-selector (or selector {:kind :json_pointer :pointer ""})]
     (result/map-ok (extract-container doc-input eff-selector opts)
                    :rendered-text))))

(defrecord JsonContentParser [limits])

(defn parser
  "Constructs a `JsonContentParser` backend for `citena.parser/ContentParser`."
  ([]
   (parser {}))
  ([{:keys [max-file-bytes max-ast-nodes]}]
   (let [default-limits (defaults/section :limits)]
     (->JsonContentParser {:max-file-bytes (if (some? max-file-bytes)
                                             max-file-bytes
                                             (:max_file_bytes default-limits))
                           :max-ast-nodes (if (some? max-ast-nodes)
                                            max-ast-nodes
                                            (:max_ast_nodes default-limits))}))))
