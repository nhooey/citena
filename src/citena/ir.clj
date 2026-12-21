(ns citena.ir
  "Canonical frontend-agnostic composition IR schema registration, tree
  traversal, extension-leaf validation, AST-safe `{{ref:id}}` slot scanning,
  and inline hash/reason leakage guards."
  (:require
   [citena.markdown.commonmark :as commonmark]
   [citena.result :as result]
   [citena.schema :as schema]
   [clojure.set :as set]
   [clojure.string :as string])
  (:import
   (citena.markdown.commonmark CommonMarkAdapter)
   (java.nio.charset StandardCharsets)))

(def ir-schema-key
  "Root Malli schema key for canonical IR documents."
  :citena/IrDocument)

(def core-node-kinds
  "Built-in IR node kinds supported without caller `:leaf-handlers`."
  #{:section :prose :excerpt :observation :bibliographic :combine :synthesize})

(def container-node-kinds
  "Built-in IR node kinds carrying child `:nodes` in `:children`."
  #{:section :combine :synthesize})

(def common-node-keys
  "Common metadata keys permitted on every built-in and extension IR node."
  #{:id :kind :title :slots :disposition :reasons :citations :traces_to :origin
    :verification_status :rejected_alternatives :witness_ids :tags :extensions})

(def ^:private ir-extensible-schema-keys
  [:citena/IrDocument :citena/IrSectionNode :citena/IrProseNode
   :citena/IrExcerptNode :citena/IrObservationNode :citena/IrBibliographicNode
   :citena/IrCombineNode :citena/IrSynthesizeNode])

(def ^:private quote-slot-re
  #"\{\{ref:([^{}\s]+)\}\}")

(def ^:private inline-hash-patterns
  [[#"(?i)\bsha256:[0-9a-f]{7,64}\b" "Inline SHA-256 digest is forbidden in agent-facing body text"]
   [#"\{\{hash:[^}]*\}\}" "Inline {{hash:...}} token is forbidden in agent-facing body text"]
   [#"\{\{border:[^}]*\}\}" "Inline {{border:...}} selector is forbidden in agent-facing body text"]
   [#"(?i)\b(?:file_sha256|container_exact_sha256|container_norm_sha256|quote_sha256)\s*:"
    "Inline anchor hash field is forbidden in agent-facing body text"]])

(def ^:private inline-reason-patterns
  [[#"\{\{reason:[^}]*\}\}" "Inline {{reason:...}} token is forbidden in agent-facing body text"]
   [#"\{\{maintainer:[^}]*\}\}" "Inline {{maintainer:...}} token is forbidden in agent-facing body text"]
   [#"(?i)\bmaintainer_reasons?\s*:" "Inline maintainer reason is forbidden in agent-facing body text"]
   [#"(?i)\baudience\s*:\s*maintainer\b" "Inline maintainer audience tag is forbidden in agent-facing body text"]
   [#"(?is)<!--.*?\bmaintainer\b.*?-->" "Inline maintainer HTML comment is forbidden in agent-facing body text"]])

(defn- escaped-at?
  [^String s idx]
  (loop [i (dec (int idx))
         backslashes 0]
    (if (and (>= i 0) (= \\ (.charAt s i)))
      (recur (dec i) (inc backslashes))
      (odd? backslashes))))

(defn- utf8-len
  [^String s]
  (alength (.getBytes s StandardCharsets/UTF_8)))

(defn- resolve-commonmark-adapter
  [p]
  (if (instance? CommonMarkAdapter p)
    p
    (commonmark/parser)))

(defn scan-quote-slots
  "Scans Markdown `body` AST-safely (skipping fenced code blocks, indented code
  blocks, inline code spans, and raw HTML) for `{{ref:id}}` quote slots.

  Returns a `citena.result` holding ordered maps
  `{:slot-id id :byte-start s :byte-end e :raw \"{{ref:id}}\"}`."
  ([body]
   (scan-quote-slots body {}))
  ([body {:keys [parser]}]
   (cond
     (nil? body) (result/ok [])
     (not (string? body)) (result/err :ir/invalid-body "Node body must be a string")
     :else
     (result/map-ok
      (commonmark/non-code-text-spans (resolve-commonmark-adapter parser) body)
      (fn [spans]
        (into []
              (mapcat (fn [{:keys [byte-start text]}]
                        (let [matcher (re-matcher quote-slot-re text)]
                          (loop [matches []]
                            (if (.find matcher)
                              (let [m-start (.start matcher)]
                                (if (escaped-at? text m-start)
                                  (recur matches)
                                  (let [prefix-bytes (utf8-len (subs text 0 m-start))
                                        match-str (.group matcher 0)
                                        match-bytes (utf8-len match-str)
                                        slot-id (.group matcher 1)]
                                    (recur (conj matches
                                                 {:slot-id slot-id
                                                  :byte-start (+ byte-start prefix-bytes)
                                                  :byte-end (+ byte-start prefix-bytes match-bytes)
                                                  :raw match-str})))))
                              matches)))))
              spans))))))

(defn extract-slot-ids
  "Returns a `citena.result` holding distinct `{{ref:id}}` IDs from `body` in
  first-appearance order, ignoring code blocks and inline code spans."
  ([body]
   (extract-slot-ids body {}))
  ([body opts]
   (result/map-ok (scan-quote-slots body opts)
                  (fn [slots]
                    (vec (distinct (map :slot-id slots)))))))

(defn scan-inline-leakage
  "Scans Markdown `body` AST-safely (inspecting text and raw HTML comments
  while skipping code blocks and inline code spans) for forbidden inline hashes,
  border selectors, and maintainer-reason syntax.

  Returns a vector of `citena.result` error maps (empty when clean)."
  ([body path]
   (scan-inline-leakage body path {}))
  ([body path {:keys [parser]}]
   (if-not (string? body)
     []
     (let [spans-res (commonmark/non-code-text-spans (resolve-commonmark-adapter parser) body {:include-html? true})]
       (if (result/err? spans-res)
         (result/errors-at spans-res path)
         (let [spans (:value spans-res)
               check-patterns (fn [code patterns]
                                (for [{:keys [text]} spans
                                      [pat msg] patterns
                                      :when (re-find pat text)]
                                  (result/error code msg path)))]
           (vec (distinct (concat (check-patterns :ir/inline-hash-leakage inline-hash-patterns)
                                  (check-patterns :ir/inline-reason-leakage inline-reason-patterns))))))))))

(defn- citation-ref-keys
  [citation]
  (remove nil? [(:id citation) (:citation_id citation) (:source_id citation)]))

(defn scope-ref-ids
  "Collects all valid `{{ref:id}}` target IDs visible from `citations` and
  optional `known-refs`."
  [citations known-refs]
  (into (set (or known-refs #{}))
        (mapcat citation-ref-keys)
        citations))

(defn resolve-citation-for-slot
  "Resolves `slot-id` against an ordered sequence of scoped citations (nearest
  scope first), preferring explicit `:id`/`:citation_id` matches over
  `:source_id`."
  [citations slot-id]
  (or (some (fn [c]
              (when (or (= slot-id (:id c))
                        (= slot-id (:citation_id c)))
                c))
            citations)
      (some (fn [c]
              (when (= slot-id (:source_id c))
                c))
            citations)))

(defn- overlay-hash-errors
  [citation path]
  (if (map? (:hashes citation))
    (schema/check-overlay-hash-pair path (:container citation) (:hashes citation))
    []))

(defn- map-schema-declares-node-identity?
  [s]
  (and (vector? s)
       (= :map (first s))
       (let [entries (if (map? (second s)) (drop 2 s) (rest s))]
         (boolean (some (fn [entry]
                          (and (vector? entry)
                               (contains? #{:id :kind} (first entry))))
                        entries)))))

(defn- add-extension-keys
  [base-schema extension-keys]
  (if (and (seq extension-keys)
           (vector? base-schema)
           (= :map (first base-schema)))
    (let [has-opts? (map? (second base-schema))
          opts (if has-opts? (second base-schema) {})
          entries (vec (if has-opts? (drop 2 base-schema) (rest base-schema)))
          existing-keys (set (map first entries))
          extra-entries (for [k (sort-by name extension-keys)
                              :when (not (contains? existing-keys k))]
                          [k {:optional true} :any])]
      (into [:map opts] (concat entries extra-entries)))
    base-schema))

(defn extend-registry
  "Builds an extended Malli schema registry incorporating caller-registered
  `:leaf-handlers` (each `{:schema MalliSchema ...}`) and optional
  `:extension-keys` permitted on IR documents and nodes."
  ([]
   (schema/base-registry))
  ([{:keys [leaf-handlers extension-keys]}]
   (let [base (schema/base-registry)
         ext-key-set (set (or extension-keys #{}))
         with-doc-ext (if (seq ext-key-set)
                        (reduce #(update %1 %2 add-extension-keys ext-key-set)
                                base
                                ir-extensible-schema-keys)
                        base)
         handler-keys (sort-by name (keys leaf-handlers))]
     (if (empty? handler-keys)
       with-doc-ext
       (let [base-multi (get with-doc-ext :citena/IrNode)
             ext-defs (into {}
                            (map (fn [leaf-kind]
                                   (let [def-key (keyword "citena.ir.ext" (name leaf-kind))
                                         base-node-schema
                                         (add-extension-keys
                                          (into [:map {:closed false}
                                                 [:kind [:= leaf-kind]]]
                                                schema/ir-common-node-entries)
                                          ext-key-set)]
                                     [def-key base-node-schema])))
                            handler-keys)
             new-multi (into base-multi
                             (map (fn [leaf-kind]
                                    [leaf-kind [:ref (keyword "citena.ir.ext" (name leaf-kind))]]))
                             handler-keys)]
         (merge with-doc-ext
                ext-defs
                {:citena/IrNode new-multi}))))))

(defn- validate-extension-leaf
  [node leaf-kind handler registry ext-key-set path]
  (let [leaf-schema (:schema handler)]
    (if (nil? leaf-schema)
      [(result/error :ir/missing-leaf-schema
                     (str "Leaf handler for " (name leaf-kind) " must declare :schema")
                     path)]
      (let [whole? (map-schema-declares-node-identity? leaf-schema)
            target (if whole?
                     node
                     (apply dissoc node (set/union common-node-keys ext-key-set)))]
        (result/errors-at (schema/validate leaf-schema target {:registry registry})
                          path)))))

(defn- validate-leaf-handlers-config
  [leaf-handlers]
  (cond
    (nil? leaf-handlers) []
    (not (map? leaf-handlers))
    [(result/error :ir/invalid-leaf-handlers
                   ":leaf-handlers must be a map of leaf-kind -> handler map"
                   [:leaf-handlers])]

    :else
    (into []
          (keep (fn [[leaf-kind handler]]
                  (cond
                    (not (keyword? leaf-kind))
                    (result/error :ir/invalid-leaf-kind
                                  (str "Extension leaf kind must be a keyword: " (pr-str leaf-kind))
                                  [:leaf-handlers leaf-kind])

                    (contains? core-node-kinds leaf-kind)
                    (result/error :ir/core-leaf-override
                                  (str "Extension leaf handler cannot override core node kind: " (name leaf-kind))
                                  [:leaf-handlers leaf-kind])

                    (not (map? handler))
                    (result/error :ir/invalid-leaf-handler
                                  (str "Leaf handler for " (name leaf-kind) " must be a map")
                                  [:leaf-handlers leaf-kind])

                    (nil? (:schema handler))
                    (result/error :ir/missing-leaf-schema
                                  (str "Leaf handler for " (name leaf-kind) " must include :schema")
                                  [:leaf-handlers leaf-kind :schema])

                    :else nil)))
          (sort-by (comp str key) leaf-handlers))))

(defn flatten-nodes
  "Returns a vector of `{:node node :path path :ancestors [...] :citations [...]}`
  entries in deterministic preorder traversal across `ir-doc`."
  [ir-doc]
  (let [walk-nodes (fn walk-nodes [nodes ancestors inherited-cits path]
                     (into []
                           (mapcat (fn [[idx node]]
                                     (let [n-path (conj path idx)
                                           scoped-cits (vec (concat (:citations node) inherited-cits))
                                           entry {:node node
                                                  :path n-path
                                                  :ancestors ancestors
                                                  :citations scoped-cits}
                                           child-entries (when (vector? (:children node))
                                                           (walk-nodes (:children node)
                                                                       (conj ancestors node)
                                                                       scoped-cits
                                                                       (conj n-path :children)))]
                                       (cons entry child-entries))))
                           (map-indexed vector nodes)))]
    (walk-nodes (:nodes ir-doc) [] (vec (:citations ir-doc)) [:nodes])))

(defn- validate-flattened-nodes
  [entries {:keys [leaf-handlers registry ext-key-set known-refs
                   validate-slots? check-leakage? parser]}]
  (:errors
   (reduce
    (fn [{:keys [seen errors]} {:keys [node path citations]}]
      (let [nid (:id node)
            kind (:kind node)
            dup-errs (if (and (some? nid) (contains? seen nid))
                       [(result/error :ir/duplicate-node-id
                                      (str "Duplicate node id: " nid)
                                      (conj path :id))]
                       [])
            next-seen (if (some? nid) (conj seen nid) seen)
            cit-errs (into []
                           (mapcat (fn [[ci c]]
                                     (overlay-hash-errors c (conj path :citations ci))))
                           (map-indexed vector (:citations node)))
            ext-errs (if (and (some? kind)
                              (not (contains? core-node-kinds kind))
                              (contains? leaf-handlers kind))
                       (validate-extension-leaf node kind (get leaf-handlers kind) registry ext-key-set path)
                       [])
            ref-ids (scope-ref-ids citations known-refs)
            body (:body node)
            slot-errs (if (and validate-slots? (string? body))
                        (let [slots-res (scan-quote-slots body {:parser parser})]
                          (if (result/err? slots-res)
                            (result/errors-at slots-res (conj path :body))
                            (into []
                                  (keep (fn [{:keys [slot-id]}]
                                          (when-not (contains? ref-ids slot-id)
                                            (result/error :ir/dangling-slot
                                                          (str "Dangling quote slot {{ref:" slot-id "}}")
                                                          (conj path :body)))))
                                  (:value slots-res))))
                        [])
            leak-errs (if (and check-leakage? (string? body))
                        (scan-inline-leakage body (conj path :body) {:parser parser})
                        [])]
        {:seen next-seen
         :errors (-> errors
                     (into dup-errs)
                     (into cit-errs)
                     (into ext-errs)
                     (into slot-errs)
                     (into leak-errs))}))
    {:seen #{} :errors []}
    entries)))

(defn validate
  "Validates a canonical IR document against `:citena/IrDocument` plus any
  caller-registered `:leaf-handlers` and `:extension-keys`, checking unique node
  IDs, overlay container hashes, dangling `{{ref:id}}` slots, and inline
  hash/reason leakage.

  Returns a `citena.result` envelope holding the validated IR document."
  ([ir-doc]
   (validate ir-doc {}))
  ([ir-doc {:keys [leaf-handlers extension-keys known-refs validate-slots? check-leakage? parser]
            :or {validate-slots? true
                 check-leakage? true
                 parser (commonmark/parser)}}]
   (let [handler-errs (validate-leaf-handlers-config leaf-handlers)]
     (if (seq handler-errs)
       (result/errors handler-errs)
       (let [ext-key-set (set (or extension-keys #{}))
             reg (extend-registry {:leaf-handlers leaf-handlers
                                   :extension-keys ext-key-set})
             schema-res (schema/validate ir-schema-key ir-doc {:registry reg})]
         (if (result/err? schema-res)
           schema-res
           (let [doc-cit-errs (into []
                                    (mapcat (fn [[ci c]]
                                              (overlay-hash-errors c [:citations ci])))
                                    (map-indexed vector (:citations ir-doc)))
                 node-errs (validate-flattened-nodes (flatten-nodes ir-doc)
                                                     {:leaf-handlers leaf-handlers
                                                      :registry reg
                                                      :ext-key-set ext-key-set
                                                      :known-refs known-refs
                                                      :validate-slots? validate-slots?
                                                      :check-leakage? check-leakage?
                                                      :parser parser})
                 all-errs (into doc-cit-errs node-errs)]
             (if (seq all-errs)
               (result/errors all-errs)
               (result/ok ir-doc)))))))))

(defn- check-malli-registry
  [leaf-handlers]
  (try
    (when (seq leaf-handlers)
      (schema/schema-for ir-schema-key (extend-registry {:leaf-handlers leaf-handlers})))
    (result/ok true)
    (catch Exception ex
      (result/err :ir/invalid-leaf-schema (.getMessage ex) [:leaf-handlers]))))

(defn validate-leaf-handlers
  "Validates a `:leaf-handlers` configuration map independently."
  [leaf-handlers]
  (let [errs (validate-leaf-handlers-config leaf-handlers)]
    (if (seq errs)
      (result/errors errs)
      (check-malli-registry leaf-handlers))))

(defn blank-body?
  "Returns true when `body` is nil or contains only whitespace."
  [body]
  (or (nil? body) (string/blank? body)))