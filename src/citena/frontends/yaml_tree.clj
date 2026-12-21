(ns citena.frontends.yaml-tree
  "Hybrid B authoring frontend (YAML 1.2 rule tree + Markdown micro-template
  bodies) lowering strictly via `citena.yaml`, `citena.schema`, and
  `citena.markdown` into canonical `citena.ir` documents."
  (:require
   [citena.frontends.manifests :as manifests]
   [citena.ir :as ir]
   [citena.markdown.commonmark :as commonmark]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.yaml :as yaml]
   [medley.core :as medley]))

(defn- coerce-keyword
  [v]
  (cond
    (keyword? v) v
    (string? v) (keyword v)
    :else v))

(defn- keywordize-shallow
  [m]
  (if (map? m)
    (update-keys m #(if (string? %) (keyword %) %))
    m))

(defn- infer-node-kind
  [node]
  (cond
    (contains? node :kind) (coerce-keyword (:kind node))
    (contains? node :children) :section
    (contains? node :body) :prose
    :else nil))

(defn- merge-tags
  [inherited own]
  (let [merged (vec (distinct (concat inherited own)))]
    (when (seq merged)
      merged)))

(defn- lower-node
  [raw-node inherited parser]
  (if-not (map? raw-node)
    (result/ok raw-node)
    (let [node (keywordize-shallow raw-node)
          kind (infer-node-kind node)
          base (-> node
                   (medley/assoc-some :kind kind)
                   (medley/update-existing :origin coerce-keyword)
                   (medley/update-existing :verification_status coerce-keyword))
          with-inherited (cond-> base
                           (and (not (contains? base :origin))
                                (some? (:origin inherited)))
                           (assoc :origin (:origin inherited))

                           (and (not (contains? base :verification_status))
                                (some? (:verification_status inherited)))
                           (assoc :verification_status (:verification_status inherited)))
          with-tags (cond
                      (and (not (contains? base :tags))
                           (seq (:tags inherited)))
                      (assoc with-inherited :tags (vec (distinct (:tags inherited))))

                      (and (vector? (:tags base))
                           (seq (:tags inherited)))
                      (assoc with-inherited :tags (merge-tags (:tags inherited) (:tags base)))

                      :else with-inherited)
          with-default-children (if (and (contains? ir/container-node-kinds kind)
                                         (not (contains? with-tags :children)))
                                  (assoc with-tags :children [])
                                  with-tags)
          next-inherited {:origin (:origin with-default-children)
                          :verification_status (:verification_status with-default-children)
                          :tags (when (vector? (:tags with-default-children))
                                  (:tags with-default-children))}]
      (result/let-ok [slots (if (string? (:body with-default-children))
                              (ir/extract-slot-ids (:body with-default-children) {:parser parser})
                              (result/ok []))
                      children (if (vector? (:children with-default-children))
                                 (result/collect
                                  (map #(lower-node % next-inherited parser)
                                       (:children with-default-children)))
                                 (result/ok nil))]
        (result/ok
         (cond-> with-default-children
           (and (seq slots) (not (contains? with-default-children :slots)))
           (assoc :slots slots)

           (some? children)
           (assoc :children children)))))))

(defn lower
  "Lowers a parsed Hybrid B map into a validated canonical `citena.ir` document.

  Applies schema-driven keyword/enum decoding via `citena.schema/decode`,
  minimal-boilerplate defaults (`:schema_version 1`, `:kind :section`/`:prose`,
  empty `:children`), top-down inheritance (`:origin`, `:verification_status`,
  `:tags`), AST-safe `{{ref:id}}` slot extraction, duplicate-ID detection,
  dangling-slot rejection, and inline hash/reason leakage checks."
  ([raw-doc]
   (lower raw-doc {}))
  ([raw-doc {:keys [leaf-handlers extension-keys known-refs parser]
             :or {parser (commonmark/parser)}}]
   (if-not (map? raw-doc)
     (result/err :yaml-tree/invalid-document
                 "Hybrid B YAML root must be a mapping")
     (result/let-ok [_ (ir/validate-leaf-handlers leaf-handlers)
                     :let [doc (keywordize-shallow raw-doc)
                           doc-inherited (medley/assoc-some {}
                                                            :origin (when (contains? doc :origin)
                                                                      (coerce-keyword (:origin doc)))
                                                            :verification_status (when (contains? doc :verification_status)
                                                                                   (coerce-keyword (:verification_status doc)))
                                                            :tags (when (vector? (:tags doc))
                                                                    (:tags doc)))
                           stripped-doc (dissoc doc :origin :verification_status)
                           normalized-doc (cond-> stripped-doc
                                            (not (contains? stripped-doc :schema_version))
                                            (assoc :schema_version 1)

                                            (not (contains? stripped-doc :nodes))
                                            (assoc :nodes []))]
                     _ (if (vector? (:nodes normalized-doc))
                         (result/ok nil)
                         (result/err :yaml-tree/invalid-nodes
                                     "Hybrid B YAML :nodes must be a sequence"
                                     [:nodes]))
                     lowered-nodes (result/collect
                                    (map-indexed (fn [idx node]
                                                   (result/map-error-path
                                                    (lower-node node doc-inherited parser)
                                                    [:nodes idx]))
                                                 (:nodes normalized-doc)))]
       (let [reg (ir/extend-registry {:leaf-handlers leaf-handlers
                                      :extension-keys (set (or extension-keys #{}))})
             ir-doc (schema/decode :citena/IrDocument
                                   (assoc normalized-doc :nodes lowered-nodes)
                                   {:registry reg})]
         (ir/validate ir-doc {:leaf-handlers leaf-handlers
                              :extension-keys extension-keys
                              :known-refs known-refs
                              :validate-slots? true
                              :check-leakage? true
                              :parser parser}))))))

(defn parse-string
  "Parses a Hybrid B YAML 1.2 document string strictly via `citena.yaml` and
  lowers it into a validated canonical `citena.ir` document."
  ([yaml-str]
   (parse-string yaml-str {}))
  ([yaml-str opts]
   (result/bind
    (yaml/parse-string yaml-str {:key-fn keyword})
    #(lower % opts))))

(defn lower-project-files
  "Lowers an in-memory `raw-files` map containing Hybrid B `document.yaml` /
  `document.yml` (or canonical `ir.yaml` / `ir.yml` / `ir.json`) plus optional
  `sources`, `citations`, `watch`, and `ledger` manifests into canonical
  `citena` project inputs `{:sources :citations :ir :ledgers :watch}`."
  ([raw-files]
   (lower-project-files raw-files {}))
  ([raw-files opts]
   (if-not (map? raw-files)
     (result/err :frontend/invalid-raw-files "raw-files must be a map of {relative-path content}")
     (let [lower-opts (select-keys opts [:leaf-handlers :extension-keys :known-refs :parser])
           [doc-path doc-raw] (manifests/find-first-file raw-files ["document.yaml" "document.yml"])
           [ir-path ir-raw] (when-not doc-path
                              (manifests/find-first-file raw-files ["ir.yaml" "ir.yml" "ir.json"]))]
       (result/let-ok [[base-manifests ir-doc]
                       (result/collect
                        [(manifests/lower-project-files raw-files opts)
                         (cond
                           doc-path
                           (result/bind
                            (manifests/decode-file-content doc-raw [doc-path])
                            (fn [text]
                              (result/map-error-path (parse-string text lower-opts) [doc-path])))

                           ir-path
                           (result/bind
                            (manifests/parse-structured-file ir-path ir-raw)
                            (fn [raw-ir]
                              (result/map-error-path
                               (result/bind
                                (ir/validate-leaf-handlers (:leaf-handlers lower-opts))
                                (fn [_]
                                  (let [reg (ir/extend-registry {:leaf-handlers (:leaf-handlers lower-opts)
                                                                 :extension-keys (set (or (:extension-keys lower-opts) #{}))})
                                        decoded (schema/decode :citena/IrDocument raw-ir {:registry reg})]
                                    (ir/validate decoded
                                                 (assoc lower-opts :validate-slots? true :check-leakage? true)))))
                               [ir-path])))

                           :else
                           (result/ok nil))])]
         (result/ok
          (cond-> base-manifests
            (some? ir-doc) (assoc :ir ir-doc))))))))

(defrecord YamlTreeFrontend [])

(defn frontend
  "Constructs the built-in `:yaml-tree` (Hybrid B) authoring frontend."
  []
  (->YamlTreeFrontend))