(ns citena.schema.bundle
  "Internal offline `urn:citena:schema:` `$ref` bundler backing `citena.schema`."
  (:require
   [cheshire.core :as json]
   [citena.defaults :as defaults]
   [citena.result :as result]
   [citena.schema.json-schema :as schema-json]
   [clojure.string :as string]))

(def ^:private citena-urn-re
  #"^urn:citena:schema:([A-Za-z0-9._-]+)(?:#/\$defs/([A-Za-z0-9._-]+))?$")

(defn- stringify-json-keys
  [node]
  (cond
    (map? node)
    (-> node
        (update-keys (fn [k]
                       (cond
                         (string? k) k
                         (keyword? k) (if (namespace k)
                                        (str (namespace k) "/" (name k))
                                        (name k))
                         :else (str k))))
        (update-vals stringify-json-keys))

    (sequential? node) (mapv stringify-json-keys node)
    :else node))

(def ^:private offline-urn-id-re
  #"^urn:[A-Za-z0-9][A-Za-z0-9-]{0,31}:[^\s#]+$")

(def ^:private schema-map-dict-keys
  #{"properties" "patternProperties" "$defs" "dependentSchemas"})

(def ^:private non-schema-value-keys
  #{"dependentRequired" "const" "enum" "examples" "default" "required"})

(defn- valid-offline-id?
  [s]
  (and (string? s)
       (boolean (re-matches offline-urn-id-re s))
       (not (string/includes? s "/nix/store"))))

(defn- collect-local-def-refs
  "Returns a set of def-names referenced via `#/$defs/<name>` inside `node`."
  [node defs-path]
  (into #{}
        (keep (fn [x]
                (when (map? x)
                  (when-let [r (get x "$ref")]
                    (when (and (string? r) (string/starts-with? r defs-path))
                      (subs r (count defs-path)))))))
        (schema-json/json-nodes node)))

(def ^:private memoized-export-catalog
  (memoize
   (fn [registry default-roots draft defs-path]
     (let [all-defs (schema-json/collect-all-defs registry defs-path)
           manifest-entries
           (into {}
                 (map (fn [[base-name schema-key]]
                        (let [doc (schema-json/transform-root-schema schema-key registry draft defs-path)
                              root-def (schema-json/ref-key->def-name schema-key)
                              def-names (conj (set (keys (get doc "$defs"))) root-def)]
                          [base-name {:root-def root-def
                                      :defs def-names}])))
                 default-roots)]
       {:all-defs all-defs
        :export-index (assoc manifest-entries "defs" {:root-def nil
                                                      :defs (set (keys all-defs))})}))))

(defn- resolve-citena-urn
  [urn export-index path]
  (if-let [[_ schema-name def-name] (re-matches citena-urn-re urn)]
    (if-let [{:keys [root-def defs]} (get export-index schema-name)]
      (cond
        (some? def-name)
        (if (contains? defs def-name)
          (result/ok def-name)
          (result/err :schema/unknown-urn
                      (str "Unknown definition " def-name " in citena schema " schema-name ": " urn)
                      path))

        (some? root-def)
        (result/ok root-def)

        :else
        (result/err :schema/unknown-urn
                    (str "Schema catalog URN requires a #/$defs/<Def> fragment: " urn)
                    path))
      (result/err :schema/unknown-urn
                  (str "Unknown citena schema name in URN: " urn)
                  path))
    (result/err :schema/unknown-urn
                (str "Malformed or unknown citena schema URN: " urn)
                path)))

(defn- scan-consumer-schema
  "Walks `node` purely, validating `$id`, `$ref`, `$defs`, and legacy
  `definitions` on schema objects (without misclassifying user property names
  under `properties`/`$defs`), and collecting resolved URN targets partitioned
  by whether each URN appears directly inside an `allOf` array."
  [node export-index]
  (letfn [(add-err [state code msg p]
            (update state :errors conj (result/error code msg p)))
          (check-map-keywords [state x path in-allof-item?]
            (let [s1 (if (contains? x "definitions")
                       (add-err state
                                :schema/legacy-definitions
                                "Legacy Draft-07 'definitions' keyword is forbidden; use Draft 2020-12 '$defs'"
                                (conj path "definitions"))
                       state)
                  s2 (if (and (contains? x "$defs") (not (map? (get x "$defs"))))
                       (add-err s1
                                :schema/invalid-input
                                "Consumer schema '$defs' must be a JSON object map"
                                (conj path "$defs"))
                       s1)
                  s3 (if (contains? x "$id")
                       (let [id-val (get x "$id")]
                         (cond
                           (not (string? id-val))
                           (add-err s2 :schema/invalid-input "Consumer schema $id must be a string" (conj path "$id"))

                           (not (valid-offline-id? id-val))
                           (add-err s2
                                    :schema/remote-id
                                    (str "Consumer schema $id must be an offline urn: identifier without remote or filesystem paths: "
                                         id-val)
                                    (conj path "$id"))

                           :else s2))
                       s2)]
              (if (contains? x "$ref")
                (let [ref-val (get x "$ref")]
                  (cond
                    (not (string? ref-val))
                    (add-err s3 :schema/invalid-input "Consumer schema $ref must be a string" (conj path "$ref"))

                    (string/starts-with? ref-val "#/definitions/")
                    (add-err s3
                             :schema/legacy-definitions
                             (str "Legacy #/definitions/ $ref is forbidden; use #/$defs/: " ref-val)
                             (conj path "$ref"))

                    (string/starts-with? ref-val "#")
                    s3

                    (string/starts-with? ref-val "urn:citena:")
                    (let [res (resolve-citena-urn ref-val export-index (conj path "$ref"))]
                      (if (result/err? res)
                        (update s3 :errors into (:errors res))
                        (let [def-name (:value res)
                              target-key (if in-allof-item? :allof-targets :direct-targets)]
                          (-> s3
                              (assoc-in [:urn->def ref-val] def-name)
                              (update target-key conj def-name)))))

                    (string/starts-with? ref-val "urn:")
                    (add-err s3
                             :schema/unknown-urn
                             (str "Unrecognized external URN $ref: " ref-val)
                             (conj path "$ref"))

                    :else
                    (add-err s3
                             :schema/remote-ref
                             (str "Consumer schema $ref must be a local # fragment or urn:citena:schema: URN: "
                                  ref-val)
                             (conj path "$ref"))))
                s3)))
          (scan [state x path in-allof-item?]
            (cond
              (map? x)
              (let [checked (check-map-keywords state x path in-allof-item?)]
                (reduce-kv (fn [st k v]
                             (cond
                               (contains? non-schema-value-keys k)
                               st

                               (and (contains? schema-map-dict-keys k) (map? v))
                               (reduce-kv (fn [st' prop-k subschema]
                                            (scan st' subschema (conj path k prop-k) false))
                                          st
                                          v)

                               (and (= "allOf" k) (sequential? v))
                               (reduce (fn [st' [idx item]]
                                         (scan st' item (conj path "allOf" idx) true))
                                       st
                                       (map-indexed vector v))

                               :else
                               (scan st v (conj path k) false)))
                           checked
                           x))

              (sequential? x)
              (reduce (fn [st [idx item]]
                        (scan st item (conj path idx) false))
                      state
                      (map-indexed vector x))

              :else
              state))]
    (scan {:errors []
           :direct-targets #{}
           :allof-targets #{}
           :urn->def {}}
          node
          []
          false)))

(defn- bfs-closure
  "Deterministically computes the reachable node set from `seeds` via sorted
  BFS where `(neighbors-fn node)` yields candidate neighbor nodes."
  [seeds neighbors-fn]
  (loop [pending (vec (sort seeds))
         seen #{}]
    (if-let [item (first pending)]
      (if (contains? seen item)
        (recur (subvec pending 1) seen)
        (let [next-items (sort (remove seen (neighbors-fn item)))]
          (recur (into (subvec pending 1) next-items)
                 (conj seen item))))
      seen)))

(defn- transitive-citena-defs
  [roots all-defs defs-path]
  (let [reachable (bfs-closure roots
                               #(filter (partial contains? all-defs)
                                        (collect-local-def-refs (get all-defs %) defs-path)))]
    (into {} (map (fn [d] [d (get all-defs d)])) reachable)))

(defn- union-branch-refs
  "Returns local `#/$defs/<name>` targets appearing directly inside `oneOf` or
  `anyOf` branches of `schema-node` (including nested inline unions)."
  [schema-node defs-path]
  (if-not (map? schema-node)
    #{}
    (let [direct-ref (when-let [r (get schema-node "$ref")]
                       (when (and (string? r) (string/starts-with? r defs-path))
                         #{(subs r (count defs-path))}))]
      (reduce (fn [acc k]
                (if-let [branches (get schema-node k)]
                  (if (sequential? branches)
                    (reduce (fn [a b] (into a (union-branch-refs b defs-path))) acc branches)
                    acc)
                  acc))
              (or direct-ref #{})
              ["oneOf" "anyOf"]))))

(defn- non-branch-refs
  "Returns local `#/$defs/<name>` targets referenced from non-union-branch
  positions (such as `properties` or `items`) inside `schema-node`."
  [schema-node defs-path]
  (if-not (map? schema-node)
    #{}
    (reduce-kv (fn [acc k v]
                 (if (or (= "oneOf" k) (= "anyOf" k))
                   (if (sequential? v)
                     (reduce (fn [a b]
                               (if (and (map? b) (contains? b "$ref"))
                                 a
                                 (into a (non-branch-refs b defs-path))))
                             acc
                             v)
                     acc)
                   (into acc (collect-local-def-refs v defs-path))))
               #{}
               (dissoc schema-node "$ref"))))

(defn- collect-closed-needed-defs
  [direct-targets allof-targets base-defs defs-path]
  (let [in-base? #(contains? base-defs %)
        allof-open-set (bfs-closure allof-targets
                                    #(filter in-base? (union-branch-refs (get base-defs %) defs-path)))
        closed-seeds (reduce (fn [acc d]
                               (into acc (filter in-base? (non-branch-refs (get base-defs d) defs-path))))
                             (set direct-targets)
                             allof-open-set)]
    (bfs-closure closed-seeds
                 #(filter in-base? (collect-local-def-refs (get base-defs %) defs-path)))))

(declare open-allof-node)

(defn- open-def-entry
  [state def-name base-defs closed-needed defs-path visiting]
  (if-let [existing (get-in state [:opened-name def-name])]
    [state existing]
    (let [raw-def (get base-defs def-name)
          [state' opened-def]
          (open-allof-node state raw-def base-defs closed-needed defs-path (conj visiting def-name))]
      (if (= raw-def opened-def)
        [(assoc-in state' [:opened-name def-name] def-name) def-name]
        (let [final-name (if (contains? closed-needed def-name)
                           (str def-name ".open")
                           def-name)]
          [(-> state'
               (assoc-in [:defs final-name] opened-def)
               (assoc-in [:opened-name def-name] final-name))
           final-name])))))

(defn- open-allof-node
  "Recursively strips `additionalProperties: false` from an `allOf`-targeted
  object schema and opens direct `oneOf`/`anyOf` `#/$defs/` object branches,
  splitting into `<Def>.open` whenever a targeted definition is also required
  by a closed reference."
  [state schema-node base-defs closed-needed defs-path visiting]
  (if-not (map? schema-node)
    [state schema-node]
    (let [[state1 opened-node]
          (reduce (fn [[st node] union-k]
                    (if (sequential? (get node union-k))
                      (let [[st' new-branches]
                            (reduce
                             (fn [[s acc] branch]
                               (let [r (when (map? branch) (get branch "$ref"))]
                                 (if (and (string? r) (string/starts-with? r defs-path))
                                   (let [bname (subs r (count defs-path))]
                                     (if (and (contains? base-defs bname)
                                              (not (contains? visiting bname)))
                                       (let [[s2 final-bname]
                                             (open-def-entry s bname base-defs closed-needed defs-path visiting)]
                                         [s2 (conj acc (assoc branch "$ref" (str defs-path final-bname)))])
                                       [s (conj acc branch)]))
                                   (let [[s2 opened-branch]
                                         (open-allof-node s branch base-defs closed-needed defs-path visiting)]
                                     [s2 (conj acc opened-branch)]))))
                             [st []]
                             (get node union-k))]
                        [st' (assoc node union-k new-branches)])
                      [st node]))
                  [state schema-node]
                  ["oneOf" "anyOf"])
          stripped (if (= false (get opened-node "additionalProperties"))
                     (dissoc opened-node "additionalProperties")
                     opened-node)]
      [state1 stripped])))

(defn- prepare-bundled-defs
  [direct-targets allof-targets all-defs defs-path closure-mode]
  (let [all-roots (into direct-targets allof-targets)
        base-defs (transitive-citena-defs all-roots all-defs defs-path)]
    (if (not= :unevaluated-properties closure-mode)
      {:defs base-defs
       :allof-def-name (into {} (map (fn [d] [d d])) allof-targets)}
      (let [closed-needed (collect-closed-needed-defs direct-targets allof-targets base-defs defs-path)
            final-state
            (reduce (fn [st target-name]
                      (let [[st' final-name]
                            (open-def-entry st target-name base-defs closed-needed defs-path #{})]
                        (assoc-in st' [:allof-def-name target-name] final-name)))
                    {:defs base-defs
                     :opened-name {}
                     :allof-def-name {}}
                    (sort allof-targets))]
        {:defs (:defs final-state)
         :allof-def-name (:allof-def-name final-state)}))))

(defn- rewrite-bundled-schema
  [node urn->def allof-def-name defs-path open-allof?]
  (let [rewrite
        (fn rewrite [x in-allof-item?]
          (cond
            (map? x)
            (let [has-citena-allof?
                  (and open-allof?
                       (sequential? (get x "allOf"))
                       (boolean (some (fn [item]
                                        (and (map? item)
                                             (contains? urn->def (get item "$ref"))))
                                      (get x "allOf"))))
                  rebuilt
                  (reduce-kv (fn [acc k v]
                               (cond
                                 (contains? non-schema-value-keys k)
                                 (assoc acc k v)

                                 (and (contains? schema-map-dict-keys k) (map? v))
                                 (assoc acc k (update-vals v #(rewrite % false)))

                                 (and (= "$ref" k) (string? v) (contains? urn->def v))
                                 (let [base-def (get urn->def v)
                                       final-def (if in-allof-item?
                                                   (get allof-def-name base-def base-def)
                                                   base-def)]
                                   (assoc acc k (str defs-path final-def)))

                                 (and (= "allOf" k) (sequential? v))
                                 (assoc acc k (mapv #(rewrite % true) v))

                                 :else
                                 (assoc acc k (rewrite v false))))
                             {}
                             x)]
              (if (and has-citena-allof?
                       (not (contains? rebuilt "unevaluatedProperties"))
                       (not (contains? rebuilt "additionalProperties")))
                (assoc rebuilt "unevaluatedProperties" false)
                rebuilt))

            (vector? x) (mapv #(rewrite % false) x)
            (sequential? x) (mapv #(rewrite % false) x)
            :else x))]
    (rewrite node false)))

(defn bundle-schema
  "Resolves offline `urn:citena:schema:<name>#/$defs/<Def>` (and manifest root
  `urn:citena:schema:<name>`) references inside a consumer Draft 2020-12 JSON
  Schema map into a single deterministic, self-contained Draft 2020-12 JSON
  Schema with sorted keys and local `#/$defs/citena.*` pointers."
  [consumer-schema {:keys [registry closure-mode default-roots]
                    :or {closure-mode :additional-properties}}]
  (cond
    (not (map? consumer-schema))
    (result/err :schema/invalid-input
                "Consumer schema must be a JSON object map"
                [])

    (not (contains? #{:additional-properties :unevaluated-properties} closure-mode))
    (result/err :schema/invalid-closure-mode
                (str "Unsupported closure-mode (expected :additional-properties or :unevaluated-properties): "
                     (pr-str closure-mode))
                [:closure-mode])

    :else
    (let [schema-cfg (defaults/section :schema)
          draft (:draft schema-cfg)
          defs-path (:definitions_path schema-cfg)
          normalized (stringify-json-keys consumer-schema)
          declared-draft (get normalized "$schema")]
      (if (and (some? declared-draft) (not= draft declared-draft))
        (result/err :schema/unsupported-draft
                    (str "Unsupported $schema dialect (expected " draft "): " (pr-str declared-draft))
                    ["$schema"])
        (let [{:keys [all-defs export-index]}
              (memoized-export-catalog registry default-roots draft defs-path)
              {:keys [errors direct-targets allof-targets urn->def]}
              (scan-consumer-schema normalized export-index)]
          (if (seq errors)
            (result/errors errors)
            (let [open-allof? (= :unevaluated-properties closure-mode)
                  {:keys [defs allof-def-name]}
                  (prepare-bundled-defs direct-targets allof-targets all-defs defs-path closure-mode)
                  existing-defs (or (get normalized "$defs") {})
                  collision-errs
                  (into []
                        (keep (fn [def-name]
                                (when (contains? existing-defs def-name)
                                  (result/error :schema/def-collision
                                                (str "Consumer $defs already defines colliding definition: " def-name)
                                                ["$defs" def-name]))))
                        (sort (keys defs)))]
              (if (seq collision-errs)
                (result/errors collision-errs)
                (let [rewritten (rewrite-bundled-schema normalized urn->def allof-def-name defs-path open-allof?)
                      rewritten-defs (or (get rewritten "$defs") {})
                      merged-defs (merge rewritten-defs defs)
                      with-defs (cond-> (assoc rewritten "$schema" draft)
                                  (seq merged-defs) (assoc "$defs" merged-defs))
                      sorted (schema-json/sort-keys-deep with-defs)
                      rendered (str (json/generate-string sorted {:pretty true}) "\n")]
                  (schema-json/assert-no-remote-id! sorted [])
                  (result/ok {:schema sorted
                              :json rendered}))))))))))
