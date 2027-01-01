(ns citena.schema.json-schema
  "Internal offline Draft 2020-12 JSON Schema generation and export helpers
  backing `citena.schema`."
  (:require
   [babashka.fs :as bfs]
   [cheshire.core :as json]
   [citena.defaults :as defaults]
   [clojure.string :as string]
   [clojure.walk :as walk]
   [malli.core :as m]
   [malli.json-schema :as json-schema]
   [malli.registry :as mr])
  (:import
   (java.io IOException)
   (java.nio.charset StandardCharsets)
   (java.nio.file AtomicMoveNotSupportedException CopyOption Files OpenOption Path StandardCopyOption)))

(defn compile-schema
  "Compiles `schema-or-key` against `definitions` combined with Malli's default
  schemas."
  [schema-or-key definitions]
  (let [form (if (keyword? schema-or-key) [:ref schema-or-key] schema-or-key)]
    (m/schema form {:registry (mr/composite-registry (m/default-schemas) definitions)})))

(defn ref-key->def-name
  "Converts a Malli schema registry key into its Draft 2020-12 `$defs` name."
  [k]
  (if (keyword? k)
    (if-let [ns-part (namespace k)]
      (str ns-part "." (name k))
      (name k))
    (str k)))

(defn- normalize-ref-string
  [s defs-path]
  (-> s
      (string/replace #"^#/definitions/" defs-path)
      (string/replace #"^#/$defs/" defs-path)))

(defn- collect-and-normalize-defs
  [schema-map defs-path]
  (letfn [(rewrite [node collected]
            (cond
              (map? node)
              (let [nested (merge (get node :$defs)
                                  (get node :definitions)
                                  (get node "$defs")
                                  (get node "definitions"))
                    collected1 (if (map? nested)
                                 (reduce-kv (fn [col k v]
                                              (let [dk (ref-key->def-name k)]
                                                (if (contains? col dk)
                                                  col
                                                  (let [[rv col'] (rewrite v col)]
                                                    (assoc col' dk rv)))))
                                            collected
                                            nested)
                                 collected)
                    cleaned (dissoc node :$defs :definitions "$defs" "definitions")]
                (reduce-kv (fn [[acc col] k v]
                             (let [nk (if (keyword? k) (name k) k)]
                               (cond
                                 (and (= nk "$ref") (string? v))
                                 [(assoc acc nk (normalize-ref-string v defs-path)) col]

                                 (and (= nk "const") (keyword? v))
                                 [(assoc acc nk (name v)) col]

                                 :else
                                 (let [[rv col'] (rewrite v col)]
                                   [(assoc acc nk rv) col']))))
                           [{} collected1]
                           cleaned))

              (vector? node)
              (reduce (fn [[acc col] item]
                        (let [[ri col'] (rewrite item col)]
                          [(conj acc ri) col']))
                      [[] collected]
                      node)

              (instance? java.util.regex.Pattern node)
              [(.pattern ^java.util.regex.Pattern node) collected]

              (keyword? node)
              [(name node) collected]

              :else
              [node collected]))]
    (let [[root collected] (rewrite schema-map {})]
      (cond-> root
        (seq collected) (assoc "$defs" collected)))))

(defn sort-keys-deep
  "Recursively converts every map in `node` to a deterministically sorted map."
  [node]
  (walk/postwalk
   (fn [x]
     (if (map? x)
       (into (sorted-map-by (fn [a b] (compare (str a) (str b)))) x)
       x))
   node))

(defn assert-no-remote-id!
  "Throws `ex-info` if any `$id` in `node` uses an `http://` or `https://` URL."
  [node path]
  (cond
    (map? node)
    (doseq [[k v] node]
      (when (and (= (if (keyword? k) (name k) (str k)) "$id")
                 (string? v)
                 (re-find #"^https?://" v))
        (throw (ex-info "Exported JSON Schema must not contain a remote $id URL"
                        {:path (conj path k)
                         :$id v})))
      (assert-no-remote-id! v (conj path k)))

    (sequential? node)
    (doseq [[idx v] (map-indexed vector node)]
      (assert-no-remote-id! v (conj path idx)))))

(def ^:private schema-extra-constraints
  {"citena.AnchorHashes"
   {"dependentRequired"
    {"container_exact_sha256" ["container_norm_sha256"]
     "container_norm_sha256" ["container_exact_sha256"]}}
   "citena.ColumnsOutputScope"
   {"dependentRequired"
    {"key_column" ["row_key"]
     "row_key" ["key_column"]}}
   "citena.DiscussionWitness"
   {"anyOf"
    [{"required" ["message_id"]}
     {"required" ["thread_uri"]}
     {"required" ["repo" "number"]}]}
   "citena.ChangeRequestWitness"
   {"anyOf"
    [{"required" ["change_id"]}
     {"required" ["thread_uri"]}
     {"required" ["repo" "number"]}]}
   "citena.StructuredStoreEntry"
   {"anyOf"
    [{"required" ["path"]}
     {"required" ["url"]}
     {"required" ["locator"]}]}
   "citena.NormalizerRequest"
   {"oneOf"
    [{"required" ["raw_utf8"]}
     {"required" ["raw_bytes_base64"]}]}})

(defn json-nodes
  "Returns a lazy sequence of all nested map and sequential nodes in `node`."
  [node]
  (tree-seq #(or (map? %) (sequential? %))
            #(if (map? %) (vals %) %)
            node))

(defn- references-ref?
  [node ref-uri]
  (boolean (some #(and (map? %) (= ref-uri (get % "$ref")))
                 (json-nodes node))))

(defn- apply-extra-constraints-to-defs
  [defs]
  (reduce-kv (fn [acc def-name extra]
               (if (contains? acc def-name)
                 (update acc def-name merge extra)
                 acc))
             defs
             schema-extra-constraints))

(defn- add-schema-extra-constraints
  [schema-key doc]
  (let [root-name (ref-key->def-name schema-key)
        with-root (if-let [extra (get schema-extra-constraints root-name)]
                    (merge doc extra)
                    doc)]
    (if (map? (get with-root "$defs"))
      (update with-root "$defs" apply-extra-constraints-to-defs)
      with-root)))

(defn transform-root-schema
  "Transforms `schema-key` from `definitions` into a sorted Draft 2020-12 JSON
  Schema document map."
  [schema-key definitions draft defs-path]
  (let [compiled (compile-schema schema-key definitions)
        raw (json-schema/transform compiled {::json-schema/definitions-path defs-path})
        normalized (collect-and-normalize-defs raw defs-path)
        ;; Unwrap non-recursive self-ref root so the top-level document carries
        ;; the object schema directly alongside `$defs` and `$schema`.
        top-ref (get normalized "$ref")
        defs (get normalized "$defs")
        unwrapped (if (and top-ref
                           (= 1 (count (dissoc normalized "$defs")))
                           (string/starts-with? top-ref defs-path))
                    (let [def-name (subs top-ref (count defs-path))
                          target (get defs def-name)
                          remaining-defs (dissoc defs def-name)]
                      (if (and (map? target)
                               (not (references-ref? defs top-ref)))
                        (cond-> target
                          (seq remaining-defs) (assoc "$defs" remaining-defs))
                        normalized))
                    normalized)
        with-constraints (add-schema-extra-constraints schema-key unwrapped)
        with-draft (assoc with-constraints "$schema" draft)
        sorted (sort-keys-deep with-draft)]
    (assert-no-remote-id! sorted [])
    sorted))

(defn collect-all-defs
  "Builds the complete sorted map of Draft 2020-12 `$defs` entries for every
  schema key in `definitions`."
  [definitions defs-path]
  (let [collected
        (reduce (fn [acc schema-key]
                  (let [compiled (compile-schema schema-key definitions)
                        raw (json-schema/transform compiled {::json-schema/definitions-path defs-path})
                        normalized (collect-and-normalize-defs raw defs-path)
                        def-name (ref-key->def-name schema-key)
                        defs (get normalized "$defs")]
                    (cond
                      (and (map? defs) (contains? defs def-name))
                      (merge acc defs)

                      (map? defs)
                      (assoc (merge acc defs) def-name (dissoc normalized "$defs"))

                      :else
                      (assoc acc def-name normalized))))
                {}
                (sort-by ref-key->def-name (keys definitions)))]
    (apply-extra-constraints-to-defs collected)))

(defn export-defs-schema-doc
  "Builds the standalone `defs.schema.json` Draft 2020-12 document map."
  [definitions draft defs-path]
  (let [all-defs (collect-all-defs definitions defs-path)
        doc {"$schema" draft
             "$id" "urn:citena:schema:defs"
             "title" "citena shared schema definitions"
             "$defs" all-defs}
        sorted (sort-keys-deep doc)]
    (assert-no-remote-id! sorted [])
    sorted))

(defn export-json-schemas
  "Exports canonical offline Draft 2020-12 JSON Schemas as a sorted map of
  `{\"<name>.schema.json\" \"<pretty JSON with trailing newline>\"}`."
  [{:keys [registry exports default-roots]}]
  (let [schema-cfg (defaults/section :schema)
        draft (:draft schema-cfg)
        defs-path (:definitions_path schema-cfg)
        roots (assoc default-roots "defs" :citena/Defs)
        pairs (or exports
                  (keep (fn [base-name]
                          (when-let [schema-key (get roots base-name)]
                            [base-name schema-key]))
                        (:exported_schemas schema-cfg)))]
    (into (sorted-map)
          (map (fn [[base-name schema-key]]
                 (let [schema-doc (if (= :citena/Defs schema-key)
                                    (export-defs-schema-doc registry draft defs-path)
                                    (transform-root-schema schema-key registry draft defs-path))]
                   [(str base-name ".schema.json")
                    (str (json/generate-string schema-doc {:pretty true}) "\n")])))
          pairs)))

(def ^:private ^"[Ljava.nio.file.CopyOption;" atomic-move-opts
  (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING]))

(def ^:private ^"[Ljava.nio.file.CopyOption;" replace-move-opts
  (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING]))

(def ^:private ^"[Ljava.nio.file.OpenOption;" empty-open-opts
  (make-array OpenOption 0))

(defn- write-file-atomic!
  [^Path target ^String content]
  (let [parent (bfs/parent target)
        bs (.getBytes content StandardCharsets/UTF_8)
        ^Path tmp (bfs/create-temp-file {:dir parent :prefix ".citena-schema-" :suffix ".part"})]
    (try
      (Files/write tmp bs empty-open-opts)
      (try
        (Files/move tmp target atomic-move-opts)
        (catch AtomicMoveNotSupportedException _
          (Files/move tmp target replace-move-opts)))
      (finally
        (try
          (bfs/delete-if-exists tmp)
          (catch IOException _ nil))))))

(defn write-json-schemas!
  "Thin effectful shell writing exported Draft 2020-12 JSON Schemas atomically
  into `out-dir`."
  [out-dir opts]
  (let [dir (bfs/path (str out-dir))
        schemas (export-json-schemas opts)]
    (bfs/create-dirs dir)
    (doseq [[filename content] schemas]
      (write-file-atomic! (bfs/path dir filename) content))
    (vec (keys schemas))))
