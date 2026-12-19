(ns citena.frontends.yaml-tree
  "Hybrid B authoring frontend (YAML 1.2 rule tree + Markdown micro-template
  bodies) lowering strictly via `citena.yaml` and `citena.markdown` into
  canonical `citena.ir` documents."
  (:require
   [citena.ir :as ir]
   [citena.markdown.commonmark :as commonmark]
   [citena.result :as result]
   [citena.yaml :as yaml]))

(def ^:private keyword-enum-fields
  [:kind :disposition :origin :verification_status])

(defn- coerce-keyword
  [v]
  (cond
    (keyword? v) v
    (string? v) (keyword v)
    :else v))

(defn- normalize-reason
  [r]
  (if (map? r)
    (cond-> r
      (contains? r :audience) (update :audience coerce-keyword))
    r))

(defn- normalize-rejected-alt
  [alt]
  (if (map? alt)
    (cond-> alt
      (vector? (:reasons alt)) (update :reasons #(mapv normalize-reason %)))
    alt))

(defn- normalize-container
  [c]
  (if (map? c)
    (cond-> c
      (contains? c :kind) (update :kind coerce-keyword))
    c))

(defn- normalize-span
  [s]
  (if (map? s)
    (cond-> s
      (contains? s :match_mode) (update :match_mode coerce-keyword))
    s))

(defn- normalize-citation
  [c]
  (if (map? c)
    (cond-> c
      (contains? c :mode) (update :mode coerce-keyword)
      (contains? c :disposition) (update :disposition coerce-keyword)
      (contains? c :origin) (update :origin coerce-keyword)
      (contains? c :verification_status) (update :verification_status coerce-keyword)
      (vector? (:reasons c)) (update :reasons #(mapv normalize-reason %))
      (map? (:container c)) (update :container normalize-container)
      (map? (:span c)) (update :span normalize-span))
    c))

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
    (let [kind (infer-node-kind raw-node)
          base (cond-> (reduce (fn [acc k]
                                 (if (contains? acc k)
                                   (update acc k coerce-keyword)
                                   acc))
                               raw-node
                               keyword-enum-fields)
                 (some? kind) (assoc :kind kind)
                 (vector? (:reasons raw-node))
                 (update :reasons #(mapv normalize-reason %))
                 (vector? (:rejected_alternatives raw-node))
                 (update :rejected_alternatives #(mapv normalize-rejected-alt %))
                 (vector? (:citations raw-node))
                 (update :citations #(mapv normalize-citation %)))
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
                                  (:tags with-default-children))}
          slots-res (if (string? (:body with-default-children))
                      (ir/extract-slot-ids (:body with-default-children) {:parser parser})
                      (result/ok []))
          children-res (if (vector? (:children with-default-children))
                         (result/collect
                          (map #(lower-node % next-inherited parser)
                               (:children with-default-children)))
                         (result/ok nil))]
      (if (result/err? slots-res)
        slots-res
        (if (result/err? children-res)
          children-res
          (let [slots (:value slots-res)
                children (:value children-res)]
            (result/ok
             (cond-> with-default-children
               (and (seq slots) (not (contains? with-default-children :slots)))
               (assoc :slots slots)

               (some? children)
               (assoc :children children)))))))))

(defn lower
  "Lowers a parsed Hybrid B map into a validated canonical `citena.ir` document.

  Applies strict keyword normalization for schema enums, minimal-boilerplate
  defaults (`:schema_version 1`, `:kind :section`/`:prose`, empty `:children`),
  top-down inheritance (`:origin`, `:verification_status`, `:tags`), AST-safe
  `{{ref:id}}` slot extraction, duplicate-ID detection, dangling-slot rejection,
  and inline hash/reason leakage checks."
  ([raw-doc]
   (lower raw-doc {}))
  ([raw-doc {:keys [leaf-handlers extension-keys known-refs parser]
             :or {parser (commonmark/parser)}}]
   (if-not (map? raw-doc)
     (result/err :yaml-tree/invalid-document
                 "Hybrid B YAML root must be a mapping")
     (let [doc-inherited (cond-> {}
                           (contains? raw-doc :origin)
                           (assoc :origin (coerce-keyword (:origin raw-doc)))
                           (contains? raw-doc :verification_status)
                           (assoc :verification_status (coerce-keyword (:verification_status raw-doc)))
                           (vector? (:tags raw-doc))
                           (assoc :tags (:tags raw-doc)))
           stripped-doc (dissoc raw-doc :origin :verification_status)
           normalized-doc (cond-> stripped-doc
                            (not (contains? stripped-doc :schema_version))
                            (assoc :schema_version 1)

                            (vector? (:citations stripped-doc))
                            (update :citations #(mapv normalize-citation %))

                            (not (contains? stripped-doc :nodes))
                            (assoc :nodes []))]
       (if-not (vector? (:nodes normalized-doc))
         (result/err :yaml-tree/invalid-nodes
                     "Hybrid B YAML :nodes must be a sequence"
                     [:nodes])
         (result/bind
          (result/collect
           (map-indexed (fn [idx node]
                          (result/map-error-path
                           (lower-node node doc-inherited parser)
                           [:nodes idx]))
                        (:nodes normalized-doc)))
          (fn [lowered-nodes]
            (let [ir-doc (assoc normalized-doc :nodes lowered-nodes)]
              (ir/validate ir-doc {:leaf-handlers leaf-handlers
                                   :extension-keys extension-keys
                                   :known-refs known-refs
                                   :validate-slots? true
                                   :check-leakage? true
                                   :parser parser})))))))))

(defn parse-string
  "Parses a Hybrid B YAML 1.2 document string strictly via `citena.yaml` and
  lowers it into a validated canonical `citena.ir` document."
  ([yaml-str]
   (parse-string yaml-str {}))
  ([yaml-str opts]
   (result/bind
    (yaml/parse-string yaml-str {:key-fn keyword})
    #(lower % opts))))