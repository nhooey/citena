(ns citena.cli-scope
  "Pure, deterministic, regex-free stdout projection selectors (`columns`,
  `json_pointer`, `border_section`) for mounted `local_cli` snapshots."
  (:require
   [cheshire.factory :as json-factory]
   [cheshire.parse :as json-parse]
   [citena.hash :as hash]
   [citena.markdown :as markdown]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.utf8 :as utf8]
   [clojure.string :as string]
   [medley.core :as medley])
  (:import
   (com.fasterxml.jackson.core JsonFactory JsonParser)
   (java.util.regex Pattern)))

(defn- ascii-blank-line?
  [^String line]
  (every? #(or (= % \space) (= % \tab)) line))

(defn- split-ascii-whitespace
  "Splits a line on maximal runs of ASCII space (`0x20`) and horizontal tab
  (`0x09`), ignoring leading and trailing horizontal whitespace."
  [^String line]
  (into [] (remove empty?) (string/split line #"[ \t]+")))

(defn- remap-schema-errors
  [res]
  (if (result/ok? res)
    res
    (result/errors
     (mapv (fn [{:keys [code message path]}]
             (let [scoped-path (into [:output_scope] path)
                   mapped-code (cond
                                 (= :schema/missing-header-row code) :scope/missing-header-row
                                 (= :pointer (first path)) :scope/invalid-json-pointer
                                 :else :scope/invalid-scope)]
               (result/error mapped-code message scoped-path)))
           (:errors res)))))

(defn- decode-and-validate-scope
  [schema-key raw-scope]
  (if-not (map? raw-scope)
    (result/err :scope/invalid-scope "output_scope must be a map" [:output_scope])
    (let [decoded (schema/decode schema-key raw-scope)]
      (remap-schema-errors (schema/validate schema-key decoded)))))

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
  [^String text scope]
  (result/let-ok [{:keys [delimiter columns header_row key_column row_key join]}
                  (decode-and-validate-scope :citena/ColumnsOutputScope
                                             (if (map? scope) (assoc scope :kind :columns) scope))
                  :let [ws-mode? (= :whitespace delimiter)
                        join-kw (or join :space)
                        delim-re (when-not ws-mode?
                                   (Pattern/compile (Pattern/quote ^String delimiter)))
                        normalized (utf8/normalize-line-endings text)
                        raw-lines (string/split normalized #"\n" -1)
                        lines (if ws-mode?
                                (into [] (remove ascii-blank-line?) raw-lines)
                                (into [] (remove empty?) raw-lines))
                        split-row (if ws-mode?
                                    split-ascii-whitespace
                                    #(string/split % delim-re -1))
                        header-idx (cond
                                     (true? header_row) 1
                                     (and (integer? header_row) (pos? header_row)) (long header_row)
                                     :else nil)]
                  _ (if (and (some? header-idx) (> header-idx (count lines)))
                      (result/err :scope/missing-header-row
                                  (str "Header row " header-idx " out of range (only " (count lines) " non-empty line(s))")
                                  [:output_scope :header_row])
                      (result/ok nil))
                  :let [{:keys [index dups]} (if (some? header-idx)
                                               (build-header-lookup (split-row (nth lines (dec header-idx))))
                                               {:index nil :dups #{}})
                        data-lines (if (some? header-idx)
                                     (subvec lines header-idx)
                                     lines)]
                  col-indices (result/collect
                               (map-indexed
                                (fn [i c]
                                  (resolve-column-index c index dups [:output_scope :columns i]))
                                columns))
                  key-idx (if (some? key_column)
                            (resolve-column-index key_column index dups [:output_scope :key_column])
                            (result/ok nil))
                  _ (if (empty? data-lines)
                      (result/err :scope/empty-projection
                                  "columns output_scope found no data rows to project"
                                  [:output_scope])
                      (result/ok nil))
                  :let [rows (mapv split-row data-lines)]
                  retained-rows (if (nil? key-idx)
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
    (let [out-sep (if (= :tab join-kw) "\t" " ")]
      (loop [r-idx 0
             emitted (transient [])]
        (if (< r-idx (count retained-rows))
          (let [cells (nth retained-rows r-idx)
                bad-col (medley/find-first #(> % (count cells)) col-indices)]
            (if (some? bad-col)
              (result/err :scope/column-out-of-range
                          (str "Column index " bad-col " out of range for row " (inc r-idx)
                               " (row has " (count cells) " column(s))")
                          [:output_scope :columns])
              (let [selected (mapv #(nth cells (dec %)) col-indices)]
                (recur (inc r-idx)
                       (conj! emitted (string/join out-sep selected))))))
          (result/ok (string/join "\n" (persistent! emitted))))))))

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

    (not (re-matches schema/rfc6901-pointer-re pointer))
    (result/err :scope/invalid-json-pointer
                (str "Invalid RFC 6901 JSON Pointer: " (pr-str pointer))
                [:output_scope :pointer])

    :else
    (result/ok
     (mapv (fn [tok]
             (-> tok
                 (string/replace "~1" "/")
                 (string/replace "~0" "~")))
           (string/split (subs pointer 1) #"/" -1)))))

(defn- parse-rfc6901-array-index
  [^String tok]
  (when (re-matches #"^(?:0|[1-9][0-9]*)$" tok)
    (try
      (Long/parseLong tok)
      (catch NumberFormatException _ nil))))

(defn resolve-json-pointer
  "Resolves parsed RFC 6901 `tokens` against decoded JSON `data` (with exact
  string map keys), returning a `citena.result`."
  [data tokens]
  (loop [cur data
         rem-tokens tokens]
    (if-let [tok (first rem-tokens)]
      (cond
        (map? cur)
        (if (contains? cur tok)
          (recur (get cur tok) (rest rem-tokens))
          (result/err :scope/json-pointer-not-found
                      (str "JSON Pointer key not found: " (pr-str tok))
                      [:output_scope :pointer]))

        (vector? cur)
        (let [idx (parse-rfc6901-array-index tok)]
          (if (and (some? idx) (< idx (count cur)))
            (recur (nth cur idx) (rest rem-tokens))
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
  (result/let-ok [tokens (parse-json-pointer pointer)
                  parsed (parse-json-strict text)
                  selected (resolve-json-pointer parsed tokens)]
    (result/ok (hash/canonical-json selected))))

(defn project-border-section
  "Extracts the UTF-8 substring bounded by literal `:start` and `:end` markers
  (with optional `:prefix`, `:suffix`, and 1-based `:occurrence`) after CRLF/CR
  normalization, matching `BorderSpan` deterministic semantics."
  [^String text scope]
  (result/let-ok [{:keys [start end prefix suffix occurrence]}
                  (decode-and-validate-scope :citena/BorderSectionOutputScope
                                             (if (map? scope) (assoc scope :kind :border_section) scope))]
    (let [normalized (utf8/normalize-line-endings text)
          start-hits (utf8/find-all-indices normalized start)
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
                        (when (and (utf8/prefix-matches? normalized start prefix)
                                   (utf8/suffix-matches? normalized end suffix))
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

(defn validate-output-scope
  "Validates the structural shape of an `output_scope` specification (`:columns`,
  `:json_pointer`, or `:border_section`) without parsing or projecting bytes."
  [output-scope]
  (if (nil? output-scope)
    (result/ok nil)
    (result/map-ok (decode-and-validate-scope :citena/OutputScope output-scope)
                   (constantly output-scope))))

(defn project-bytes
  "Projects raw UTF-8 CLI stdout `doc-input` (byte array or string) through
  `output-scope`, returning `{:ok true :value {:text projected :kind kind}}` or
  a structured `:scope/*` `citena.result` error."
  [doc-input output-scope]
  (if-not (map? output-scope)
    (result/err :scope/invalid-scope "output_scope must be a map" [:output_scope])
    (result/let-ok [{:keys [^String text]} (markdown/decode-input doc-input)
                    :let [k (:kind output-scope)
                          kind (if (string? k) (keyword k) k)]
                    projected (case kind
                                :columns (project-columns text output-scope)
                                :json_pointer (project-json-pointer text output-scope)
                                :border_section (project-border-section text output-scope)
                                (result/err :scope/invalid-scope
                                            (str "Unsupported output_scope kind: " (pr-str k))
                                            [:output_scope :kind]))]
      (result/ok {:text projected
                  :kind kind}))))
