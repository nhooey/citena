(ns citena.api
  "Small, deep, pure public Clojure library facade hiding internal module wiring
  behind uniform `citena.result` envelopes and explicit dependency injection.

  Every function in this namespace validates inputs against `citena.schema`,
  respects `citena.privacy` redaction unless `:show-private true`, and performs
  zero implicit filesystem, clock, or network I/O."
  (:require
   [cheshire.core :as json]
   [citena.anchor :as anchor]
   [citena.compose :as compose]
   [citena.defaults :as defaults]
   [citena.drift :as drift]
   [citena.emit :as emit]
   [citena.emit.provenance :as emit-prov]
   [citena.frontends.yaml-tree :as yaml-tree]
   [citena.graph :as graph]
   [citena.hash :as hash]
   [citena.ir :as ir]
   [citena.ledger :as ledger]
   [citena.markdown.commonmark :as commonmark]
   [citena.privacy :as privacy]
   [citena.recovery :as recovery]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.synth :as synth]
   [citena.yaml :as yaml])
  (:import
   (clojure.lang RestFn)
   (java.lang.reflect Method)))

(def ^:private ir-citation-only-keys
  [:id :citation_id :quote])

(defn- coerce-kw
  [v]
  (cond
    (keyword? v) v
    (string? v) (keyword v)
    :else v))

(defn- keywordize-keys-shallow
  [m]
  (if (map? m)
    (reduce-kv (fn [acc k v]
                 (assoc acc (if (string? k) (keyword k) k) v))
               {}
               m)
    m))

(defn- keywordize-keys-deep
  [x]
  (cond
    (map? x)
    (reduce-kv (fn [acc k v]
                 (assoc acc (if (string? k) (keyword k) k) (keywordize-keys-deep v)))
               {}
               x)

    (vector? x) (mapv keywordize-keys-deep x)
    (sequential? x) (mapv keywordize-keys-deep x)
    :else x))

(defn- update-if-present
  [m k f]
  (if (contains? m k)
    (update m k f)
    m))

(defn- normalize-reason
  [r]
  (if (map? r)
    (-> (keywordize-keys-shallow r)
        (update-if-present :audience coerce-kw))
    r))

(defn- normalize-reasons
  [rs]
  (if (vector? rs) (mapv normalize-reason rs) rs))

(defn- normalize-rejected-alt
  [alt]
  (if (map? alt)
    (-> (keywordize-keys-shallow alt)
        (update-if-present :reasons normalize-reasons))
    alt))

(defn- normalize-container
  [c]
  (if (map? c)
    (-> (keywordize-keys-shallow c)
        (update-if-present :kind coerce-kw))
    c))

(defn- normalize-span
  [s]
  (if (map? s)
    (-> (keywordize-keys-shallow s)
        (update-if-present :match_mode coerce-kw))
    s))

(defn- normalize-hashes
  [h]
  (keywordize-keys-shallow h))

(defn- normalize-release-range
  [rr]
  (keywordize-keys-shallow rr))

(defn- normalize-string-keyed-map
  [m val-fn]
  (if (map? m)
    (reduce-kv (fn [acc k v]
                 (assoc acc (if (keyword? k) (name k) (str k)) (val-fn v)))
               {}
               m)
    m))

(defn- normalize-work
  [w]
  (if (map? w)
    (-> (keywordize-keys-shallow w)
        (update-if-present :identifiers #(normalize-string-keyed-map % identity)))
    w))

(defn- normalize-witness
  [w]
  (if (map? w)
    (-> (keywordize-keys-shallow w)
        (update-if-present :kind coerce-kw)
        (update-if-present :visibility coerce-kw)
        (update-if-present :artifact_hashes #(normalize-string-keyed-map % identity))
        (update-if-present :details keywordize-keys-deep))
    w))

(defn- normalize-source-entry
  [entry]
  (if (map? entry)
    (-> (keywordize-keys-shallow entry)
        (update-if-present :witness normalize-witness)
        (update-if-present :container normalize-container)
        (update-if-present :span normalize-span)
        (update-if-present :hashes normalize-hashes))
    entry))

(defn- normalize-sources-catalog
  [raw]
  (if (map? raw)
    (-> (keywordize-keys-shallow raw)
        (update-if-present :works #(normalize-string-keyed-map % normalize-work))
        (update-if-present :sources #(normalize-string-keyed-map % normalize-source-entry)))
    raw))

(defn- normalize-citation
  [c]
  (if (map? c)
    (-> (keywordize-keys-shallow c)
        (update-if-present :mode coerce-kw)
        (update-if-present :disposition coerce-kw)
        (update-if-present :origin coerce-kw)
        (update-if-present :verification_status coerce-kw)
        (update-if-present :reasons normalize-reasons)
        (update-if-present :container normalize-container)
        (update-if-present :span normalize-span)
        (update-if-present :hashes normalize-hashes)
        (update-if-present :release_range normalize-release-range))
    c))

(defn- normalize-citations-manifest
  [raw]
  (if (map? raw)
    (-> (keywordize-keys-shallow raw)
        (update-if-present :origin coerce-kw)
        (update-if-present :disposition coerce-kw)
        (update-if-present :verification_status coerce-kw)
        (update-if-present :reasons normalize-reasons)
        (update-if-present :release_range normalize-release-range)
        (update-if-present :rejected_alternatives
                           #(if (vector? %) (mapv normalize-rejected-alt %) %))
        (update-if-present :citations
                           #(if (vector? %) (mapv normalize-citation %) %)))
    raw))

(defn- normalize-observation-entry
  [e]
  (if (map? e)
    (-> (keywordize-keys-shallow e)
        (update-if-present :outcome coerce-kw)
        (update-if-present :artifact_hashes #(normalize-string-keyed-map % identity))
        (update-if-present :release_range normalize-release-range)
        (update-if-present :reasons normalize-reasons)
        (update-if-present :details keywordize-keys-deep))
    e))

(defn- normalize-ledger
  [raw]
  (if (map? raw)
    (-> (keywordize-keys-shallow raw)
        (update-if-present :entries
                           #(if (vector? %) (mapv normalize-observation-entry %) %)))
    raw))

(defn- normalize-synth-entry
  [e]
  (if (map? e)
    (-> (keywordize-keys-shallow e)
        (update-if-present :params keywordize-keys-deep))
    e))

(defn- normalize-synth-lock
  [raw]
  (if (map? raw)
    (-> (keywordize-keys-shallow raw)
        (update-if-present :entries #(normalize-string-keyed-map % normalize-synth-entry)))
    raw))

(defn- normalize-ir-node
  [n]
  (if (map? n)
    (-> (keywordize-keys-shallow n)
        (update-if-present :kind coerce-kw)
        (update-if-present :disposition coerce-kw)
        (update-if-present :origin coerce-kw)
        (update-if-present :verification_status coerce-kw)
        (update-if-present :reasons normalize-reasons)
        (update-if-present :rejected_alternatives
                           #(if (vector? %) (mapv normalize-rejected-alt %) %))
        (update-if-present :citations
                           #(if (vector? %) (mapv normalize-citation %) %))
        (update-if-present :params keywordize-keys-deep)
        (update-if-present :details keywordize-keys-deep)
        (update-if-present :extensions keywordize-keys-deep)
        (update-if-present :children
                           #(if (vector? %) (mapv normalize-ir-node %) %)))
    n))

(defn- normalize-ir-doc
  [raw]
  (if (map? raw)
    (-> (keywordize-keys-shallow raw)
        (update-if-present :origin coerce-kw)
        (update-if-present :verification_status coerce-kw)
        (update-if-present :citations
                           #(if (vector? %) (mapv normalize-citation %) %))
        (update-if-present :extensions keywordize-keys-deep)
        (update-if-present :nodes
                           #(if (vector? %) (mapv normalize-ir-node %) %)))
    raw))

(defn- normalize-watch-entry
  [w]
  (if (map? w)
    (let [m (keywordize-keys-shallow w)
          source-id (or (:source_id m) (:source-id m))
          pinned-paths (or (:pinned_paths m) (:pinned-paths m))
          pinned-hashes (or (:pinned_hashes m) (:pinned-hashes m))]
      (cond-> {:patterns (vec (or (:patterns m) []))}
        (some? source-id) (assoc :source_id source-id)
        (some? pinned-paths) (assoc :pinned-paths (set pinned-paths))
        (some? pinned-hashes) (assoc :pinned-hashes (normalize-string-keyed-map pinned-hashes identity))))
    w))

(defn- parse-yaml-string
  [s path]
  (result/map-error-path (yaml/parse-string s) path))

(defn- parse-json-string
  [s path]
  (if-not (string? s)
    (result/err :api/invalid-json "JSON input must be a string" path)
    (try
      (result/ok (json/parse-string s))
      (catch Exception ex
        (result/err :api/invalid-json
                    (str "Failed to parse JSON: " (.getMessage ex))
                    path)))))

(defn- resolve-parser
  [opts]
  (or (:markdown-adapter opts)
      (:parser opts)
      (commonmark/parser)))

(defn- resolve-show-private
  [config opts]
  (true? (if (contains? opts :show-private)
           (:show-private opts)
           (get-in config [:privacy :show_private] false))))

(defn- resolve-strict?
  [config opts]
  (boolean (if (contains? opts :strict?)
             (:strict? opts)
             (get-in config [:drift :strict] true))))

(defn- resolve-registry
  [opts]
  (or (:registry opts) (schema/base-registry)))

(defn- fn-accepts-3-args?
  [f]
  (or (and (instance? RestFn f)
           (<= (.getRequiredArity ^RestFn f) 3))
      (boolean (some (fn [^Method m]
                       (and (= "invoke" (.getName m))
                            (== 3 (.getParameterCount m))))
                     (.getDeclaredMethods (class f))))))

(defn- adapt-source-store
  "Adapts an in-memory map `{source-id {rel-path bytes-or-str}}`, a 2-arg
  `(fn [source-id rel-path] bytes-or-nil)`, or a 3-arg
  `(fn [source-id rel-path overlay] bytes-or-nil)` into the 3-arg store
  signature expected by `citena.drift`."
  [store]
  (cond
    (nil? store) nil

    (map? store)
    (fn [source-id rel-path _overlay]
      (let [by-source (get store source-id)]
        (cond
          (and (map? by-source) (some? rel-path)) (get by-source rel-path)
          (contains? store [source-id rel-path]) (get store [source-id rel-path])
          :else nil)))

    (ifn? store)
    (if (fn-accepts-3-args? store)
      store
      (fn [source-id rel-path _overlay]
        (store source-id rel-path)))

    :else store))

(defn- catch-containment
  [f]
  (try
    (f)
    (catch clojure.lang.ExceptionInfo ex
      (if-let [err (:citena/containment-error (ex-data ex))]
        (result/errors [err])
        (throw ex)))))
(defn- adapt-source-inventory
  [opts]
  (cond
    (map? (:source-inventory opts)) (:source-inventory opts)
    (ifn? (:source-inventory opts)) ((:source-inventory opts))
    (map? (:source-store opts))
    (reduce-kv (fn [acc k v]
                 (if (and (string? k) (map? v))
                   (assoc acc k v)
                   acc))
               {}
               (:source-store opts))
    :else {}))

(defn- load-sources
  [raw-project]
  (let [raw-res (cond
                  (contains? raw-project :sources-yaml)
                  (parse-yaml-string (:sources-yaml raw-project) [:sources])

                  (contains? raw-project :sources)
                  (if (nil? (:sources raw-project))
                    (result/ok nil)
                    (result/ok (:sources raw-project)))

                  :else
                  (result/ok nil))]
    (result/bind raw-res
                 (fn [raw]
                   (if (nil? raw)
                     (result/ok nil)
                     (let [normalized (normalize-sources-catalog raw)]
                       (result/map-error-path
                        (schema/validate :citena/SourcesCatalog normalized)
                        [:sources])))))))

(defn- load-citations-manifest
  [raw-project]
  (let [raw-res (cond
                  (contains? raw-project :citations-yaml)
                  (parse-yaml-string (:citations-yaml raw-project) [:citations])

                  (contains? raw-project :citations)
                  (if (nil? (:citations raw-project))
                    (result/ok nil)
                    (result/ok (:citations raw-project)))

                  :else
                  (result/ok nil))]
    (result/bind raw-res
                 (fn [raw]
                   (if (nil? raw)
                     (result/ok nil)
                     (let [normalized (normalize-citations-manifest raw)]
                       (result/map-error-path
                        (schema/validate :citena/CitationsManifest normalized)
                        [:citations])))))))

(defn- load-ir-document
  [raw-project {:keys [leaf-handlers extension-keys known-refs] :as opts}]
  (let [parser (resolve-parser opts)
        lower-opts {:leaf-handlers leaf-handlers
                    :extension-keys extension-keys
                    :known-refs known-refs
                    :parser parser}]
    (cond
      (some? (:document-yaml raw-project))
      (result/map-error-path
       (yaml-tree/parse-string (:document-yaml raw-project) lower-opts)
       [:document])

      (some? (:ir raw-project))
      (result/map-error-path
       (ir/validate (normalize-ir-doc (:ir raw-project))
                    (assoc lower-opts :validate-slots? true :check-leakage? true))
       [:ir])

      (some? (:document raw-project))
      (result/map-error-path
       (yaml-tree/lower (normalize-ir-doc (:document raw-project)) lower-opts)
       [:document])

      :else
      (result/ok nil))))

(defn- load-ledgers
  [raw-project opts]
  (let [ledger-detail-schemas (:ledger-detail-schemas opts)
        registry (resolve-registry opts)
        as-of (:as-of opts)
        raw-entries (cond
                      (seq (:ledgers-yaml raw-project))
                      (map-indexed (fn [i s]
                                     (parse-yaml-string s [:ledgers i]))
                                   (:ledgers-yaml raw-project))

                      (vector? (:ledgers raw-project))
                      (map result/ok (:ledgers raw-project))

                      (some? (:ledger raw-project))
                      [(result/ok (:ledger raw-project))]

                      :else
                      [])]
    (result/collect
     (map-indexed
      (fn [idx res]
        (result/bind
         res
         (fn [raw]
           (let [normalized (normalize-ledger raw)]
             (result/map-error-path
              (ledger/validate-ledger normalized
                                      {:ledger-detail-schemas ledger-detail-schemas
                                       :registry registry
                                       :as-of as-of})
              [:ledgers idx])))))
      raw-entries))))

(defn- load-synth-lock
  [raw-project]
  (let [raw (or (:synth-lock raw-project) (:synth_lock raw-project))
        raw-res (cond
                  (some? (:synth-lock-json raw-project))
                  (parse-json-string (:synth-lock-json raw-project) [:synth-lock])

                  (some? raw)
                  (result/ok raw)

                  :else
                  (result/ok nil))]
    (result/bind raw-res
                 (fn [parsed]
                   (if (nil? parsed)
                     (result/ok nil)
                     (let [normalized (normalize-synth-lock parsed)]
                       (result/map-error-path
                        (schema/validate :citena/SynthLock normalized)
                        [:synth-lock])))))))

(defn- subtree-has-citations?
  [node]
  (boolean
   (or (seq (:citations node))
       (some subtree-has-citations? (:children node)))))

(defn- ir-citation->graph-citation
  [c]
  (apply dissoc c ir-citation-only-keys))

(defn- ir-node->graph-node
  [node]
  (let [has-children? (boolean (seq (:children node)))
        inherited-status-covered? (and has-children?
                                       (contains? #{:verified :partial} (:verification_status node))
                                       (empty? (:citations node))
                                       (some subtree-has-citations? (:children node)))
        base {:id (:id node)}
        cits (when (seq (:citations node))
               (mapv ir-citation->graph-citation (:citations node)))]
    (cond-> base
      (some? (:disposition node)) (assoc :disposition (:disposition node))
      (some? (:origin node)) (assoc :origin (:origin node))
      (and (some? (:verification_status node))
           (not inherited-status-covered?))
      (assoc :verification_status (:verification_status node))
      (some? (:reasons node)) (assoc :reasons (:reasons node))
      (seq (:traces_to node)) (assoc :traces_to (:traces_to node))
      (seq (:witness_ids node)) (assoc :witness_ids (:witness_ids node))
      (seq (:rejected_alternatives node)) (assoc :rejected_alternatives (:rejected_alternatives node))
      (some? (:lock_id node)) (assoc :lock_id (:lock_id node))
      (seq cits) (assoc :citations cits))))

(defn- manifest->graph-node
  [manifest]
  (when manifest
    (let [cits (vec (:citations manifest))]
      (cond-> {:id "manifest"
               :citations cits}
        (some? (:disposition manifest)) (assoc :disposition (:disposition manifest))
        (some? (:origin manifest)) (assoc :origin (:origin manifest))
        (some? (:verification_status manifest)) (assoc :verification_status (:verification_status manifest))
        (some? (:reasons manifest)) (assoc :reasons (:reasons manifest))
        (seq (:traces_to manifest)) (assoc :traces_to (:traces_to manifest))
        (seq (:rejected_alternatives manifest))
        (assoc :rejected_alternatives (:rejected_alternatives manifest))))))

(defn- build-project-graph
  [raw-project sources-catalog manifest ir-doc synth-lock]
  (let [works (merge (or (:works raw-project) {})
                     (or (:works sources-catalog) {}))
        sources (or (:sources sources-catalog) {})
        witnesses (or (:witnesses raw-project) {})
        ir-nodes (when ir-doc
                   (into {}
                         (map (fn [{:keys [node]}]
                                [(:id node) (ir-node->graph-node node)]))
                         (ir/flatten-nodes ir-doc)))
        manifest-node (manifest->graph-node manifest)
        collision? (and (some? manifest-node) (contains? ir-nodes "manifest"))
        nodes (cond-> (or ir-nodes {})
                (and (some? manifest-node) (not collision?))
                (assoc "manifest" manifest-node))
        locks (when synth-lock
                (reduce-kv (fn [acc k v]
                             (assoc acc k (cond-> v
                                            (some? (:witness_ids v)) (assoc :witness_ids (:witness_ids v))
                                            (some? (:source_ids v)) (assoc :source_ids (:source_ids v)))))
                           {}
                           (:entries synth-lock)))]
    (if collision?
      (result/err :api/manifest-id-collision
                  "Document node id \"manifest\" collides with standalone citations manifest"
                  [:ir :nodes])
      (result/ok
       (cond-> {:works works
                :sources sources
                :witnesses witnesses
                :nodes nodes}
         (seq locks) (assoc :synthesis_locks locks))))))

(defn- collect-all-citations
  [manifest ir-doc]
  (let [from-manifest (map-indexed
                       (fn [idx c]
                         (cond-> (assoc c :disposition (or (:disposition c) (:disposition manifest)))
                           (nil? (:citation_id c)) (assoc :citation_id (str "manifest#" idx))))
                       (or (:citations manifest) []))
        from-ir (when ir-doc
                  (mapcat (fn [{:keys [node]}]
                            (map-indexed
                             (fn [idx c]
                               (let [cid (or (:citation_id c)
                                             (:id c)
                                             (str (:id node) "#" idx))]
                                 (cond-> (assoc c :citation_id cid)
                                   (nil? (:disposition c))
                                   (assoc :disposition (or (:disposition node) :included))
                                   (and (nil? (:pinned_text c)) (some? (:quote c)))
                                   (assoc :pinned_text (:quote c)))))
                             (or (:citations node) [])))
                          (ir/flatten-nodes ir-doc)))]
    (vec (concat from-manifest from-ir))))

(defn load-project
  "Validates and normalizes an in-memory project specification into a canonical
  loaded project map with zero filesystem, clock, or network I/O.

  Recognized `raw-project` keys (all optional):
  - `:defaults` — sparse project-level config overrides merged over shipped defaults.
  - `:sources` / `:sources-yaml` — `sources.yaml` catalog.
  - `:citations` / `:citations-yaml` — standalone `citations.yaml` manifest.
  - `:document` / `:document-yaml` / `:ir` — Hybrid B tree or canonical IR document.
  - `:ledger` / `:ledgers` / `:ledgers-yaml` — observation ledger(s).
  - `:synth-lock` / `:synth-lock-json` — committed `synth.lock.json` lockfile.
  - `:watch` — watch-gap rule entries.
  - `:works` / `:witnesses` — optional top-level graph entries.

  Returns a `citena.result` envelope."
  ([raw-project]
   (load-project raw-project {}))
  ([raw-project opts]
   (if-not (map? raw-project)
     (result/err :api/invalid-project "Project must be a map")
     (let [cfg-res (result/bind
                    (defaults/resolve-config (:defaults raw-project))
                    #(defaults/resolve-config % (:defaults opts)))
           handlers-res (ir/validate-leaf-handlers (:leaf-handlers opts))
           sources-res (load-sources raw-project)
           citations-res (load-citations-manifest raw-project)
           ir-res (load-ir-document raw-project opts)
           ledgers-res (load-ledgers raw-project opts)
           lock-res (load-synth-lock raw-project)
           watch-res (let [w (:watch raw-project)]
                       (if (or (nil? w) (sequential? w))
                         (result/ok (mapv normalize-watch-entry (or w [])))
                         (result/err :api/invalid-watch ":watch must be a sequence" [:watch])))
           pre-errs (vec (concat (when (result/err? cfg-res) (:errors cfg-res))
                                 (when (result/err? handlers-res) (:errors handlers-res))
                                 (when (result/err? sources-res) (:errors sources-res))
                                 (when (result/err? citations-res) (:errors citations-res))
                                 (when (result/err? ir-res) (:errors ir-res))
                                 (when (result/err? ledgers-res) (:errors ledgers-res))
                                 (when (result/err? lock-res) (:errors lock-res))
                                 (when (result/err? watch-res) (:errors watch-res))))]
       (if (seq pre-errs)
         (result/errors pre-errs)
         (let [config (:value cfg-res)
               sources-catalog (:value sources-res)
               manifest (:value citations-res)
               ir-doc (:value ir-res)
               ledgers (:value ledgers-res)
               synth-lock (:value lock-res)
               watch (:value watch-res)
               strict? (resolve-strict? config opts)
               graph-map-res (build-project-graph raw-project sources-catalog manifest ir-doc synth-lock)]
           (result/bind
            graph-map-res
            (fn [graph-map]
              (let [graph-res (graph/validate-graph graph-map {:strict? strict?})]
                (if (result/err? graph-res)
                  graph-res
                  (let [validated-graph (:value graph-res)]
                    (result/ok
                     {::loaded? true
                      ::strict? strict?
                      ::project-defaults (:defaults raw-project)
                      :config config
                      :sources-catalog sources-catalog
                      :works (:works validated-graph)
                      :sources (:sources validated-graph)
                      :witnesses (:witnesses validated-graph)
                      :citations-manifest manifest
                      :ir ir-doc
                      :ledgers ledgers
                      :synth-lock synth-lock
                      :watch watch
                      :graph validated-graph
                      :all-citations (collect-all-citations manifest ir-doc)}))))))))))))

(defn- scrub-for-project
  [proj data show-private]
  (if show-private
    data
    (let [placeholder (get-in (:config proj) [:privacy :redacted_path_placeholder] "[redacted-local-file]")
          records (conj (vec (vals (get-in proj [:graph :nodes])))
                        {:citations (vec (:all-citations proj))})
          priv-paths (privacy/collect-private-paths (:sources proj)
                                                    (:witnesses proj)
                                                    records)]
      (privacy/scrub-private-strings data priv-paths placeholder))))

(defn- ensure-loaded
  [project opts]
  (let [strict-escalation? (and (map? project)
                                (true? (::loaded? project))
                                (contains? opts :strict?)
                                (true? (:strict? opts))
                                (not (true? (::strict? project))))]
    (if (and (map? project)
             (true? (::loaded? project))
             (not strict-escalation?)
             (nil? (:defaults opts))
             (nil? (:leaf-handlers opts))
             (nil? (:extension-keys opts))
             (nil? (:ledger-detail-schemas opts)))
      (result/ok project)
      (load-project (if (map? project)
                      (if (::loaded? project)
                        (cond-> {}
                          (some? (::project-defaults project)) (assoc :defaults (::project-defaults project))
                          (some? (:sources-catalog project)) (assoc :sources (:sources-catalog project))
                          (some? (:citations-manifest project)) (assoc :citations (:citations-manifest project))
                          (some? (:ir project)) (assoc :ir (:ir project))
                          (seq (:ledgers project)) (assoc :ledgers (:ledgers project))
                          (some? (:synth-lock project)) (assoc :synth-lock (:synth-lock project))
                          (seq (:watch project)) (assoc :watch (:watch project))
                          (seq (:works project)) (assoc :works (:works project))
                          (seq (:witnesses project)) (assoc :witnesses (:witnesses project)))
                        project)
                      project)
                    opts))))

(defn drift
  "Evaluates 4-state citation drift and `:watch` gaps offline against the
  injected `:source-store`, returning a validated `:citena/DriftReport` inside
  a `citena.result` envelope."
  ([project]
   (drift project {}))
  ([project opts]
   (catch-containment
    (fn []
      (result/bind
       (ensure-loaded project opts)
       (fn [proj]
         (let [config (:config proj)
               strict? (resolve-strict? config opts)
               show-private (resolve-show-private config opts)
               fail-on (or (:fail-on opts) (get-in config [:drift :fail_on] [:quote-drift]))
               watch-gaps? (if (contains? opts :watch-gaps?)
                             (:watch-gaps? opts)
                             (get-in config [:drift :watch_gaps] true))
               report (drift/evaluate-drift
                       (:all-citations proj)
                       {:sources (when (seq (:sources proj)) (:sources proj))
                        :source-store (adapt-source-store (:source-store opts))
                        :watch (or (:watch opts) (:watch proj))
                        :source-inventory (adapt-source-inventory opts)
                        :strict? strict?
                        :fail-on fail-on
                        :watch-gaps? watch-gaps?
                        :show-private show-private
                        :parser (resolve-parser opts)})]
           (result/map-ok
            (schema/validate :citena/DriftReport report)
            #(scrub-for-project proj % show-private)))))))))

(defn recover
  "Proposes isolated, non-mutating heuristic re-anchor candidates for drifted
  citations via `citena.recovery`, redacted via `citena.privacy` unless
  `:show-private true`."
  ([project]
   (recover project {}))
  ([project opts]
   (catch-containment
    (fn []
      (result/bind
       (ensure-loaded project opts)
       (fn [proj]
         (let [config (:config proj)
               show-private (resolve-show-private config opts)
               parser (resolve-parser opts)
               store (adapt-source-store (:source-store opts))
               sources (:sources proj)
               drift-report (drift/evaluate-drift
                             (:all-citations proj)
                             {:sources (when (seq sources) sources)
                              :source-store store
                              :strict? false
                              :watch-gaps? false
                              :show-private true
                              :parser parser})
               include-all? (true? (:all? opts))
               target-source (:source-id opts)
               target-citation (:citation-id opts)
               selected (->> (map vector (:all-citations proj) (:results drift-report))
                             (filter (fn [[cit item]]
                                       (and (or include-all?
                                                (= :quote-drift (:status item)))
                                            (or (nil? target-source)
                                                (= target-source (:source_id cit)))
                                            (or (nil? target-citation)
                                                (= target-citation (:citation_id cit)))))))
               proposals-res
               (result/collect
                (map (fn [[cit item]]
                       (let [overlay-res (drift/merge-source-overlay (when (seq sources) sources) cit)]
                         (if (result/err? overlay-res)
                           (result/ok {:citation_id (:citation_id cit)
                                       :source_id (:source_id cit)
                                       :status (:status item)
                                       :reason (:reason item)
                                       :mutated false
                                       :candidates []})
                           (let [overlay (:value overlay-res)
                                 raw-source (when store
                                              (store (:source_id overlay) (:path overlay) overlay))]
                             (if (nil? raw-source)
                               (result/ok {:citation_id (:citation_id cit)
                                           :source_id (:source_id overlay)
                                           :status (:status item)
                                           :reason :missing-file
                                           :mutated false
                                           :candidates []})
                               (result/map-ok
                                (recovery/propose-candidates
                                 raw-source
                                 (cond-> {:path (:path overlay)
                                          :witness (:witness overlay)
                                          :container (:container overlay)
                                          :span (:span overlay)}
                                   (some? (:pinned_text cit))
                                   (assoc :pinned_quote (:pinned_text cit)))
                                 (cond-> {:parser parser
                                          :show-private show-private}
                                   (some? (:max-candidates opts))
                                   (assoc :max-candidates (:max-candidates opts))
                                   (some? (:match-threshold opts))
                                   (assoc :match-threshold (:match-threshold opts))
                                   (some? (:match-distance opts))
                                   (assoc :match-distance (:match-distance opts))))
                                (fn [prop-val]
                                  (privacy/redact-provenance
                                   (cond-> {:citation_id (:citation_id cit)
                                            :source_id (:source_id overlay)
                                            :status (:status item)
                                            :reason (:reason item)
                                            :mutated false
                                            :candidates (:candidates prop-val)}
                                     (some? (:witness overlay))
                                     (assoc :witness (:witness overlay)))
                                   {:show-private show-private}))))))))
                     selected))]
           (result/map-ok proposals-res
                          (fn [proposals]
                            (scrub-for-project proj
                                               {:mutated false
                                                :proposals proposals}
                                               show-private))))))))))

(defn- assoc-excerpt-keys
  [excerpts cit value]
  (let [explicit-keys (remove nil? [(:id cit) (:citation_id cit)])
        with-explicit (reduce (fn [m k] (assoc m k value)) excerpts explicit-keys)
        sid (:source_id cit)]
    (if (and (some? sid) (not (contains? with-explicit sid)))
      (assoc with-explicit sid value)
      with-explicit)))

(defn- resolve-transclude-excerpts
  [proj store parser base-excerpts lenient?]
  (let [sources (:sources proj)
        transcludes (filter #(and (= :transclude (:mode %))
                                  (not (#{:omitted :rejected :superseded} (:disposition %))))
                            (:all-citations proj))]
    (if (or (nil? store) (empty? transcludes))
      (result/ok (or base-excerpts {}))
      (reduce (fn [acc cit]
                (result/bind
                 acc
                 (fn [excerpts]
                   (let [primary-key (or (:id cit) (:citation_id cit) (:source_id cit))]
                     (if (and (some? primary-key) (contains? excerpts primary-key))
                       (result/ok excerpts)
                       (let [overlay-res (drift/merge-source-overlay (when (seq sources) sources) cit)]
                         (if (result/err? overlay-res)
                           (result/ok excerpts)
                           (let [overlay (:value overlay-res)
                                 raw (store (:source_id overlay) (:path overlay) overlay)]
                             (if (or (nil? raw) (nil? (:span overlay)))
                               (result/ok excerpts)
                               (let [anchor-res (anchor/resolve-anchor
                                                 raw
                                                 {:container (:container overlay)
                                                  :span (:span overlay)}
                                                 {:parser parser})]
                                 (if (result/err? anchor-res)
                                   (if lenient?
                                     (let [fallback (or (:quote cit) (:pinned_text cit) "")]
                                       (result/ok (assoc-excerpt-keys excerpts cit fallback)))
                                     anchor-res)
                                   (let [q (:quote (:value anchor-res))]
                                     (result/ok (assoc-excerpt-keys excerpts cit q))))))))))))))
              (result/ok (or base-excerpts {}))
              transcludes))))

(defn- evaluate-project-ledgers
  [proj opts]
  (let [eval-opts {:as-of (:as-of opts)
                   :target-hashes (:target-hashes opts)
                   :target-release (:target-release opts)
                   :ledger-detail-schemas (:ledger-detail-schemas opts)
                   :registry (resolve-registry opts)}]
    (result/collect
     (map-indexed (fn [idx l]
                    (result/map-error-path
                     (ledger/evaluate-ledger l eval-opts)
                     [:ledgers idx]))
                  (:ledgers proj)))))

(defn- assemble-with-synth
  ([proj opts require-synth?]
   (assemble-with-synth proj opts require-synth? false))
  ([proj opts require-synth? lenient-excerpts?]
   (if (nil? (:ir proj))
     (result/err :api/missing-ir "Project has no :ir or :document to compose")
     (let [config (:config proj)
           parser (resolve-parser opts)
           store (adapt-source-store (:source-store opts))
           show-private (resolve-show-private config opts)]
       (result/bind
        (resolve-transclude-excerpts proj store parser (:excerpts opts) lenient-excerpts?)
        (fn [excerpts]
          (let [base-opts (cond-> {:excerpts excerpts
                                   :leaf-handlers (or (:leaf-handlers opts) {})
                                   :extension-keys (:extension-keys opts)
                                   :known-refs (:known-refs opts)
                                   :node-classifier (:node-classifier opts)
                                   :ctx (or (:ctx opts) {})
                                   :include-agent-reasons? (true? (:include-agent-reasons? opts))
                                   :base-level (or (:base-level opts) 1)
                                   :overflow (or (:overflow opts) :clamp)
                                   :normalize-atx? (true? (:normalize-atx? opts))
                                   :synth-outputs {}
                                   :require-synth? false
                                   :show-private show-private
                                   :parser parser})]
            (result/bind
             (compose/assemble (:ir proj) base-opts)
             (fn [pass1]
               (result/bind
                (synth/verify-lock (:synth_nodes pass1)
                                   (:synth-lock proj)
                                   {:sources (:sources proj)
                                    :witnesses (:witnesses proj)
                                    :show-private show-private})
                (fn [synth-res]
                  (result/bind
                   (evaluate-project-ledgers proj opts)
                   (fn [ledger-results]
                     (result/bind
                      (if (and (seq (:synth_nodes pass1))
                               (or (seq (:outputs synth-res)) require-synth?))
                        (compose/assemble (:ir proj)
                                          (assoc base-opts
                                                 :synth-outputs (:outputs synth-res)
                                                 :require-synth? (boolean require-synth?)))
                        (result/ok pass1))
                      (fn [assembled]
                        (result/ok
                         (assoc assembled
                                :works (:works proj)
                                :sources (:sources proj)
                                :witnesses (:witnesses proj)
                                :synth synth-res
                                :ledgers ledger-results)))))))))))))))))

(defn compose
  "Deterministically composes the project's IR tree with `:leaf-handlers`,
  `:node-classifier`, offline `synth.lock.json` verification, and evaluated
  observation ledgers (zero implicit I/O)."
  ([project]
   (compose project {}))
  ([project opts]
   (catch-containment
    (fn []
      (result/bind
       (ensure-loaded project opts)
       #(assemble-with-synth % opts (boolean (:require-synth? opts))))))))

(defn build
  "Composes and emits the deterministic `{relative-path -> utf8-content}` map
  using `:primary-output`, `:emit-primary?`, `:emit-rationale?`,
  `:emit-provenance?`, and `:projectors` without writing to disk."
  ([project]
   (build project {}))
  ([project opts]
   (catch-containment
    (fn []
      (result/bind
       (ensure-loaded project opts)
       (fn [proj]
         (let [config (:config proj)
               show-private (resolve-show-private config opts)
               require-synth? (if (contains? opts :require-synth?)
                                (boolean (:require-synth? opts))
                                true)
               emit-opts (cond-> {:primary-output (:primary-output opts)
                                  :emit-primary? (if (contains? opts :emit-primary?)
                                                   (boolean (:emit-primary? opts))
                                                   true)
                                  :emit-rationale? (if (contains? opts :emit-rationale?)
                                                     (boolean (:emit-rationale? opts))
                                                     true)
                                  :emit-provenance? (if (contains? opts :emit-provenance?)
                                                      (boolean (:emit-provenance? opts))
                                                      true)
                                  :projectors (or (:projectors opts) [])
                                  :show-private show-private
                                  :parser (resolve-parser opts)}
                           (some? (:rationale-path opts)) (assoc :rationale-path (:rationale-path opts))
                           (some? (:provenance-path opts)) (assoc :provenance-path (:provenance-path opts)))]
           (if (some? (:ir proj))
             (result/bind
              (assemble-with-synth proj opts require-synth?)
              (fn [resolved-ctx]
                (result/bind
                 (emit/emit resolved-ctx emit-opts)
                 (fn [files]
                   (result/ok {:files files
                               :context resolved-ctx
                               :synth (:synth resolved-ctx)
                               :ledgers (:ledgers resolved-ctx)})))))
             (result/bind
              (evaluate-project-ledgers proj opts)
              (fn [ledger-results]
                (let [empty-ctx {:tree []
                                 :records []
                                 :collapsed_ids []
                                 :omitted_by_renderer []
                                 :synth_nodes []
                                 :works (:works proj)
                                 :sources (:sources proj)
                                 :witnesses (:witnesses proj)
                                 :synth {:fresh? true :results [] :outputs {} :summary {:total 0}}
                                 :ledgers ledger-results}]
                  (result/bind
                   (emit/emit empty-ctx (assoc emit-opts :emit-primary? false))
                   (fn [files]
                     (result/ok {:files files
                                 :context empty-ctx
                                 :synth (:synth empty-ctx)
                                 :ledgers ledger-results}))))))))))))))

(defn- filter-synth-nodes
  [synth-nodes node-ids]
  (if (seq node-ids)
    (let [wanted (set node-ids)]
      (filterv #(contains? wanted (or (:node_id %) (:id %))) synth-nodes))
    synth-nodes))

(defn synth-plan
  "Computes an offline synthesis plan for non-`:fresh` `synthesize` nodes with
  `citena.privacy`-redacted diffs."
  ([project]
   (synth-plan project {}))
  ([project opts]
   (catch-containment
    (fn []
      (result/bind
       (ensure-loaded project opts)
       (fn [proj]
         (result/bind
          (assemble-with-synth proj opts false true)
          (fn [resolved-ctx]
            (let [nodes (filter-synth-nodes (:synth_nodes resolved-ctx) (:node-ids opts))
                  show-private (resolve-show-private (:config proj) opts)]
              (result/map-ok
               (synth/plan-synthesis nodes
                                     (:synth-lock proj)
                                     {:sources (:sources proj)
                                      :witnesses (:witnesses proj)
                                      :previous-inputs (or (:previous-inputs opts) {})
                                      :show-private show-private})
               #(scrub-for-project proj % show-private)))))))))))

(defn synth-lock
  "Runs the caller-supplied `:synthesizer` adapter for non-`:fresh` (or
  `:force? true`) `synthesize` nodes and returns the updated validated lock
  map plus canonical RFC 8785 JCS `:lock-json`."
  ([project]
   (synth-lock project {}))
  ([project opts]
   (catch-containment
    (fn []
      (result/bind
       (ensure-loaded project opts)
       (fn [proj]
         (result/bind
          (assemble-with-synth proj opts false)
          (fn [resolved-ctx]
            (let [nodes (filter-synth-nodes (:synth_nodes resolved-ctx) (:node-ids opts))
                  show-private (resolve-show-private (:config proj) opts)]
              (result/map-ok
               (synth/run-synthesis nodes
                                    (:synth-lock proj)
                                    (:synthesizer opts)
                                    {:sources (:sources proj)
                                     :witnesses (:witnesses proj)
                                     :force? (boolean (:force? opts))
                                     :show-private show-private})
               (fn [res]
                 (let [scrubbed (scrub-for-project proj res show-private)]
                   (assoc scrubbed :lock-json (synth/canonical-lock-json (:lock scrubbed)))))))))))))))

(defn- ledger-has-failure?
  [ledger-res strict?]
  (let [summary (:summary ledger-res)]
    (or (pos? (:changed summary 0))
        (pos? (:expired summary 0))
        (and strict? (pos? (:inconclusive summary 0))))))

(defn verify
  "Runs full offline verification across the provenance graph, 4-state citation
  drift, `:watch` gaps, `synth.lock.json` freshness, and observation ledgers
  with deterministic `:as-of` injection and universal `citena.privacy` redaction."
  ([project]
   (verify project {}))
  ([project opts]
   (catch-containment
    (fn []
      (result/bind
       (ensure-loaded project opts)
       (fn [proj]
         (let [config (:config proj)
               strict? (resolve-strict? config opts)
               show-private (resolve-show-private config opts)
               fail-on (or (:fail-on opts) (get-in config [:drift :fail_on] [:quote-drift]))
               watch-gaps? (if (contains? opts :watch-gaps?)
                             (:watch-gaps? opts)
                             (get-in config [:drift :watch_gaps] true))
               drift-report (drift/evaluate-drift
                             (:all-citations proj)
                             {:sources (when (seq (:sources proj)) (:sources proj))
                              :source-store (adapt-source-store (:source-store opts))
                              :watch (or (:watch opts) (:watch proj))
                              :source-inventory (adapt-source-inventory opts)
                              :strict? strict?
                              :fail-on fail-on
                              :watch-gaps? watch-gaps?
                              :show-private show-private
                              :parser (resolve-parser opts)})
               synth-and-ledgers-res
               (if (some? (:ir proj))
                 (result/map-ok
                  (assemble-with-synth proj opts false true)
                  (fn [resolved-ctx]
                    {:synth (:synth resolved-ctx)
                     :ledgers (:ledgers resolved-ctx)}))
                 (result/map-ok
                  (evaluate-project-ledgers proj opts)
                  (fn [ledgers]
                    {:synth {:fresh? true
                             :results []
                             :outputs {}
                             :summary {:total 0
                                       :fresh 0
                                       :stale-inputs 0
                                       :stale-prompt 0
                                       :stale-config 0
                                       :missing-lock 0
                                       :corrupt-output 0}}
                     :ledgers ledgers})))]
           (result/bind
            synth-and-ledgers-res
            (fn [{:keys [synth ledgers]}]
              (let [drift-failed? (or (pos? (get-in drift-report [:summary :failed] 0))
                                      (and strict?
                                           (pos? (get-in drift-report [:summary :watch_gaps] 0))))
                    synth-failed? (not (true? (:fresh? synth)))
                    ledger-failed? (boolean (some #(ledger-has-failure? % strict?) ledgers))
                    passed? (not (or drift-failed? synth-failed? ledger-failed?))
                    failures (cond-> []
                               (pos? (get-in drift-report [:summary :quote-drift] 0))
                               (conj :quote-drift)
                               (and strict? (pos? (get-in drift-report [:summary :context-drift] 0)))
                               (conj :context-drift)
                               (and strict? (pos? (get-in drift-report [:summary :watch_gaps] 0)))
                               (conj :watch-gaps)
                               synth-failed? (conj :stale-synth)
                               (some #(pos? (get-in % [:summary :changed] 0)) ledgers)
                               (conj :ledger-changed)
                               (some #(pos? (get-in % [:summary :expired] 0)) ledgers)
                               (conj :ledger-expired)
                               (and strict? (some #(pos? (get-in % [:summary :inconclusive] 0)) ledgers))
                               (conj :ledger-inconclusive))
                    payload {:passed? passed?
                             :strict? strict?
                             :exit_code (if passed? 0 1)
                             :failures failures
                             :drift drift-report
                             :synth synth
                             :ledgers ledgers}]
                (result/ok
                 (scrub-for-project proj
                                    (privacy/redact-provenance payload {:show-private show-private})
                                    show-private))))))))))))

(defn provenance
  "Executes provenance queries (`:report`, `:clusters`, `:frontier`, or
  `:blast-radius`) against the validated project graph, redacting private
  witnesses unless `:show-private true`."
  ([project]
   (provenance project {}))
  ([project opts]
   (catch-containment
    (fn []
      (result/bind
       (ensure-loaded project opts)
       (fn [proj]
         (let [query (or (:query opts) :report)
               show-private (resolve-show-private (:config proj) opts)
               redact-opts {:show-private show-private}
               graph-map (:graph proj)]
           (case query
             (:clusters :author-clusters)
             (result/ok (scrub-for-project proj
                                           (graph/author-clusters graph-map redact-opts)
                                           show-private))

             (:frontier :first-party-frontier)
             (result/ok (scrub-for-project proj
                                           (graph/first-party-frontier graph-map redact-opts)
                                           show-private))

             :blast-radius
             (if-let [target (:target opts)]
               (result/ok (scrub-for-project proj
                                             (graph/blast-radius graph-map target redact-opts)
                                             show-private))
               (result/err :api/missing-target
                           "blast-radius query requires :target"
                           [:target]))

             :report
             (let [ctx-res (if (some? (:ir proj))
                             (assemble-with-synth proj opts false)
                             (result/map-ok
                              (evaluate-project-ledgers proj opts)
                              (fn [ledgers]
                                {:works (:works proj)
                                 :sources (:sources proj)
                                 :witnesses (:witnesses proj)
                                 :records []
                                 :synth_nodes []
                                 :ledgers ledgers})))]
               (result/bind
                ctx-res
                (fn [ctx]
                  (let [report (emit-prov/build-report ctx redact-opts)]
                    (result/map-ok
                     (emit-prov/validate-report report)
                     (fn [valid-report]
                       {:report valid-report
                        :json (str (hash/canonical-json valid-report) "\n")}))))))

             (result/err :api/unknown-query
                         (str "Unsupported provenance query: " (pr-str query))
                         [:query])))))))))

(defn pairs
  "Returns deterministic claim-versus-pinned-source review pairs redacted via
  `citena.privacy` unless `:show-private true`."
  ([project]
   (pairs project {}))
  ([project opts]
   (result/bind
    (ensure-loaded project opts)
    (fn [proj]
      (let [show-private (resolve-show-private (:config proj) opts)
            raw-pairs (graph/claim-source-pairs (:graph proj) {:show-private show-private})]
        (result/ok (scrub-for-project proj raw-pairs show-private)))))))

(defn export-schemas
  "Returns the canonical offline Draft 2020-12 JSON Schema bundle as a sorted
  map of `{\"<name>.schema.json\" \"<pretty JSON>\"}`."
  ([]
   (export-schemas {}))
  ([opts]
   (let [registry (or (:registry opts) (schema/base-registry))
         exports (:exports opts)]
     (result/ok (schema/export-json-schemas (cond-> {:registry registry}
                                              (some? exports) (assoc :exports exports)))))))
