(ns citena.api
  "Small, deep, pure public Clojure library facade hiding internal module wiring
  behind uniform `citena.result` envelopes and explicit dependency injection.

  Every function in this namespace validates inputs against `citena.schema`,
  respects `citena.privacy` redaction unless `:show-private true`, and performs
  zero implicit filesystem, clock, or network I/O."
  (:require
   [citena.anchor :as anchor]
   [citena.compose :as compose]
   [citena.defaults :as defaults]
   [citena.drift :as drift]
   [citena.emit :as emit]
   [citena.emit.provenance :as emit-prov]
   [citena.frontend :as frontend]
   [citena.frontends.manifests :as manifests]
   [citena.frontends.yaml-tree :as yaml-tree]
   [citena.graph :as graph]
   [citena.ir :as ir]
   [citena.ledger :as ledger]
   [citena.markdown.commonmark :as commonmark]
   [citena.parser :as parser]
   [citena.pin :as pin]
   [citena.policy :as policy]
   [citena.privacy :as privacy]
   [citena.recovery :as recovery]
   [citena.result :as result]
   [citena.routes :as routes]
   [citena.schema :as schema]
   [citena.snapshot :as snapshot]
   [citena.synth :as synth]
   [medley.core :as medley])
  (:import
   (clojure.lang RestFn)
   (java.lang.reflect Method)))

(def ^:private ir-citation-only-keys
  [:id :citation_id :quote])

(defn- resolve-parsers
  [opts]
  (parser/resolve-parsers opts))

(defn- resolve-parser
  [opts]
  (or (:markdown-adapter opts)
      (:parser opts)
      (get-in opts [:parsers :markdown])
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

(defn- resolve-check-mode
  [config opts]
  (cond
    (true? (:full-audit opts)) :full
    (some? (:check-mode opts)) (keyword (:check-mode opts))
    :else (keyword (get-in config [:drift :check_mode] :layered))))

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
       (result/bind
        (ir/validate-leaf-handlers leaf-handlers)
        (fn [_]
          (let [reg (ir/extend-registry {:leaf-handlers leaf-handlers
                                         :extension-keys (set (or extension-keys #{}))})
                decoded (schema/decode :citena/IrDocument (:ir raw-project) {:registry reg})]
            (ir/validate decoded
                         (assoc lower-opts :validate-slots? true :check-leakage? true)))))
       [:ir])

      (some? (:document raw-project))
      (result/map-error-path
       (yaml-tree/lower (:document raw-project) lower-opts)
       [:document])

      :else
      (result/ok nil))))

(defn- subtree-has-citations?
  [node]
  (boolean
   (or (seq (:citations node))
       (some subtree-has-citations? (:children node)))))

(defn- ir-citation->graph-citation
  [c]
  (apply dissoc c ir-citation-only-keys))

(defn- assoc-common-graph-node-fields
  [base src]
  (medley/assoc-some base
                     :disposition (:disposition src)
                     :origin (:origin src)
                     :reasons (:reasons src)
                     :traces_to (when (seq (:traces_to src)) (:traces_to src))
                     :rejected_alternatives (when (seq (:rejected_alternatives src))
                                              (:rejected_alternatives src))))

(defn- ir-node->graph-node
  [node]
  (let [has-children? (boolean (seq (:children node)))
        inherited-status-covered? (and has-children?
                                       (contains? #{:verified :partial} (:verification_status node))
                                       (empty? (:citations node))
                                       (some subtree-has-citations? (:children node)))
        cits (when (seq (:citations node))
               (mapv ir-citation->graph-citation (:citations node)))]
    (-> {:id (:id node)}
        (assoc-common-graph-node-fields node)
        (medley/assoc-some :verification_status (when-not inherited-status-covered?
                                                  (:verification_status node))
                           :witness_ids (when (seq (:witness_ids node)) (:witness_ids node))
                           :source_id (:source_id node)
                           :witness_id (:witness_id node)
                           :lock_id (:lock_id node)
                           :citations (when (seq cits) cits)))))

(defn- manifest->graph-node
  [manifest]
  (when manifest
    (-> {:id "manifest"
         :citations (vec (:citations manifest))}
        (assoc-common-graph-node-fields manifest)
        (medley/assoc-some :verification_status (:verification_status manifest)))))

(defn- build-project-graph
  [raw-project config sources-catalog manifest ir-doc synth-lock]
  (let [works (merge (or (:works raw-project) {})
                     (or (:works sources-catalog) {}))
        profiles (or (:profiles sources-catalog) {})
        base-profiles (get-in config [:drift :profiles])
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
        locks (:entries synth-lock)]
    (if collision?
      (result/err :api/manifest-id-collision
                  "Document node id \"manifest\" collides with standalone citations manifest"
                  [:ir :nodes])
      (result/ok
       (cond-> {:works works
                :profiles profiles
                :base-profiles base-profiles
                :max-ignore-span-chars (get-in config [:limits :max_ignore_span_chars])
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

(def ^:private frontend-output-keys
  [:works :sources :witnesses :citations :ir :ledgers :watch])

(defn- resolve-frontend-input
  [raw-project config opts]
  (let [raw-files (or (:raw-files raw-project) (:raw-files opts))
        requested-fe (or (:frontend opts) (:frontend raw-project))]
    (cond
      (some? raw-files)
      (result/map-ok
       (frontend/lower-raw-files
        raw-files
        (medley/assoc-some {:config config
                            :parsers (resolve-parsers opts)
                            :parser (resolve-parser opts)
                            :registry (resolve-registry opts)}
                           :frontend requested-fe
                           :frontends (:frontends opts)
                           :leaf-handlers (:leaf-handlers opts)
                           :extension-keys (:extension-keys opts)
                           :known-refs (:known-refs opts)
                           :ledger-detail-schemas (:ledger-detail-schemas opts)
                           :as-of (:as-of opts)))
       (fn [{:keys [frontend-id lowered]}]
         {:frontend-id frontend-id
          :project (merge (select-keys lowered frontend-output-keys)
                          (select-keys raw-project [:defaults :synth-lock :synth_lock :synth-lock-json]))}))

      (some? requested-fe)
      (result/map-ok
       (frontend/lookup-frontend (frontend/resolve-frontends opts) requested-fe)
       (fn [fe]
         (let [fid (frontend/frontend-id fe)
               proj (if (= :manifests fid)
                      (dissoc raw-project :document :document-yaml :ir)
                      raw-project)]
           {:frontend-id fid
            :project proj})))

      :else
      (result/ok {:frontend-id nil
                  :project raw-project}))))

(defn load-project
  "Validates and normalizes an in-memory project specification into a canonical
  loaded project map with zero filesystem, clock, or network I/O.

  Recognized `raw-project` keys (all optional):
  - `:defaults` — sparse project-level config overrides merged over shipped defaults.
  - `:raw-files` — in-memory `{relative-path utf8-string-or-bytes}` lowered through `citena.frontend`.
  - `:frontend` — optional `citena.frontend/Frontend` instance or registered keyword id.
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
     (result/let-ok [[config _]
                     (result/collect
                      [(result/bind (defaults/resolve-config (:defaults raw-project))
                                    #(defaults/resolve-config % (:defaults opts)))
                       (ir/validate-leaf-handlers (:leaf-handlers opts))])
                     {:keys [frontend-id project]} (resolve-frontend-input raw-project config opts)
                     [sources-catalog manifest ir-doc ledgers synth-lock watch]
                     (result/collect
                      [(manifests/load-sources project)
                       (manifests/load-citations-manifest project)
                       (load-ir-document project opts)
                       (manifests/load-ledgers project opts)
                       (manifests/load-synth-lock project)
                       (manifests/load-watch project)])
                     :let [strict? (resolve-strict? config opts)]
                     graph-map (build-project-graph project config sources-catalog manifest ir-doc synth-lock)
                     validated-graph (graph/validate-graph graph-map {:strict? strict?})]
       (result/ok
        (medley/assoc-some
         {::loaded? true
          ::strict? strict?
          ::project-defaults (:defaults raw-project)
          :config config
          :sources-catalog sources-catalog
          :profiles (:profiles validated-graph)
          :works (:works validated-graph)
          :sources (:sources validated-graph)
          :witnesses (:witnesses validated-graph)
          :citations-manifest manifest
          :ir ir-doc
          :ledgers ledgers
          :synth-lock synth-lock
          :watch watch
          :graph validated-graph
          :all-citations (collect-all-citations manifest ir-doc)}
         :frontend-id frontend-id))))))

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
             (nil? (:raw-files opts))
             (nil? (:frontend opts))
             (nil? (:frontends opts))
             (nil? (:leaf-handlers opts))
             (nil? (:extension-keys opts))
             (nil? (:ledger-detail-schemas opts)))
      (result/ok project)
      (load-project (if (map? project)
                      (if (::loaded? project)
                        (medley/assoc-some {}
                                           :defaults (::project-defaults project)
                                           :sources (:sources-catalog project)
                                           :citations (:citations-manifest project)
                                           :ir (:ir project)
                                           :ledgers (when (seq (:ledgers project)) (:ledgers project))
                                           :synth-lock (:synth-lock project)
                                           :watch (when (seq (:watch project)) (:watch project))
                                           :works (when (seq (:works project)) (:works project))
                                           :witnesses (when (seq (:witnesses project)) (:witnesses project)))
                        project)
                      project)
                    opts))))

(defn- with-project
  [project opts f]
  (catch-containment
   #(result/bind (ensure-loaded project opts) f)))

(defn- eval-project-drift
  [proj opts {:keys [citations source-store strict? watch-gaps? show-private no-suppress?]}]
  (let [config (:config proj)
        fail-on (or (:fail-on opts) (get-in config [:drift :fail_on] [:quote-drift]))
        eff-watch-gaps? (if (some? watch-gaps?)
                          watch-gaps?
                          (if (contains? opts :watch-gaps?)
                            (:watch-gaps? opts)
                            (get-in config [:drift :watch_gaps] true)))]
    (drift/evaluate-drift
     (if (some? citations) citations (:all-citations proj))
     {:sources (when (seq (:sources proj)) (:sources proj))
      :profiles (:profiles proj)
      :base-profiles (get-in config [:drift :profiles])
      :source-store (if (some? source-store)
                      source-store
                      (adapt-source-store (:source-store opts)))
      :watch (or (:watch opts) (:watch proj))
      :source-inventory (if (false? watch-gaps?) {} (adapt-source-inventory opts))
      :strict? (if (some? strict?) strict? (resolve-strict? config opts))
      :fail-on fail-on
      :watch-gaps? eff-watch-gaps?
      :check-mode (resolve-check-mode config opts)
      :no-suppress? (if (some? no-suppress?) no-suppress? (boolean (:no-suppress? opts)))
      :max-ignore-span-chars (get-in config [:limits :max_ignore_span_chars])
      :show-private (if (some? show-private) show-private (resolve-show-private config opts))
      :parsers (resolve-parsers opts)
      :source-providers (:source-providers opts)
      :providers (merge (:providers config) (:providers opts))})))

(def ^:private empty-synth-result
  {:fresh? true
   :results []
   :outputs {}
   :summary {:total 0
             :fresh 0
             :stale-inputs 0
             :stale-prompt 0
             :stale-config 0
             :missing-lock 0
             :corrupt-output 0}})

(defn- empty-project-context
  [proj ledger-results]
  {:tree []
   :records []
   :collapsed_ids []
   :omitted_by_renderer []
   :synth_nodes []
   :works (:works proj)
   :sources (:sources proj)
   :witnesses (:witnesses proj)
   :synth empty-synth-result
   :ledgers ledger-results})

(defn drift
  "Evaluates 4-state citation drift and `:watch` gaps offline against the
  injected `:source-store`, returning a validated `:citena/DriftReport` inside
  a `citena.result` envelope.

  Options include `:strict?`, `:fail-on`, `:watch-gaps?`, `:check-mode`,
  `:full-audit`, `:no-suppress?`, `:show-suppressed?`, and `:show-private`."
  ([project]
   (drift project {}))
  ([project opts]
   (with-project project opts
     (fn [proj]
       (let [show-private (resolve-show-private (:config proj) opts)
             report (eval-project-drift proj opts {:show-private show-private})]
         (result/map-ok
          (schema/validate :citena/DriftReport report)
          #(scrub-for-project proj % show-private)))))))

(defn recover
  "Proposes isolated, non-mutating heuristic re-anchor candidates for drifted
  citations via `citena.recovery`, redacted via `citena.privacy` unless
  `:show-private true`."
  ([project]
   (recover project {}))
  ([project opts]
   (with-project project opts
     (fn [proj]
       (let [config (:config proj)
             show-private (resolve-show-private config opts)
             parsers (resolve-parsers opts)
             store (adapt-source-store (:source-store opts))
             sources (:sources proj)
             max-ignore-span-chars (get-in config [:limits :max_ignore_span_chars])
             policy-opts {:profiles (:profiles proj)
                          :base-profiles (get-in config [:drift :profiles])
                          :max-ignore-span-chars max-ignore-span-chars}
             drift-report (eval-project-drift proj opts
                                              {:source-store store
                                               :strict? false
                                               :watch-gaps? false
                                               :no-suppress? false
                                               :show-private true})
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
             empty-proposal
             (fn [cit item overlay default-reason]
               (privacy/redact-provenance
                (medley/assoc-some {:citation_id (:citation_id cit)
                                    :source_id (or (:source_id overlay) (:source_id cit))
                                    :status (:status item)
                                    :reason (or (:reason item) default-reason)
                                    :mutated false
                                    :candidates []}
                                   :witness (:witness overlay))
                {:show-private show-private}))
             proposals-res
             (result/collect
              (map (fn [[cit item]]
                     (let [overlay-res (drift/merge-source-overlay (when (seq sources) sources) cit policy-opts)]
                       (if (result/err? overlay-res)
                         (result/ok (empty-proposal cit item nil (:reason item)))
                         (let [overlay (:value overlay-res)
                               raw-source (when store
                                            (store (:source_id overlay) (:path overlay) overlay))
                               span (:span overlay)
                               has-pattern? (boolean (or (seq (:pinned_text cit))
                                                         (seq (:exact span))
                                                         (and (seq (:start span))
                                                              (seq (:end span)))))]
                           (cond
                             (nil? raw-source)
                             (result/ok (empty-proposal cit item overlay :missing-file))

                             (not has-pattern?)
                             (result/ok (empty-proposal cit item overlay (:reason item)))

                             :else
                             (let [prop-res
                                   (recovery/propose-candidates
                                    raw-source
                                    (medley/assoc-some {:path (:path overlay)
                                                        :witness (:witness overlay)
                                                        :container (:container overlay)
                                                        :span (:span overlay)}
                                                       :output_scope (:output_scope overlay)
                                                       :pinned_quote (:pinned_text cit))
                                    (medley/assoc-some {:parsers parsers
                                                        :show-private show-private
                                                        :effective-policy (:effective_policy overlay)
                                                        :max-ignore-span-chars max-ignore-span-chars}
                                                       :max-candidates (:max-candidates opts)
                                                       :match-threshold (:match-threshold opts)
                                                       :match-distance (:match-distance opts)))]
                               (if (and (result/err? prop-res)
                                        (= "scope" (some-> prop-res :errors first :code namespace)))
                                 (result/ok (empty-proposal cit item overlay (:reason item)))
                                 (result/map-ok
                                  prop-res
                                  (fn [prop-val]
                                    (privacy/redact-provenance
                                     (medley/assoc-some {:citation_id (:citation_id cit)
                                                         :source_id (:source_id overlay)
                                                         :status (:status item)
                                                         :reason (:reason item)
                                                         :mutated false
                                                         :candidates (:candidates prop-val)}
                                                        :witness (:witness overlay))
                                     {:show-private show-private}))))))))))
                   selected))]
         (result/map-ok proposals-res
                        (fn [proposals]
                          (scrub-for-project proj
                                             {:mutated false
                                              :proposals proposals}
                                             show-private))))))))

(defn- assoc-excerpt-keys
  [excerpts cit value]
  (let [explicit-keys (remove nil? [(:id cit) (:citation_id cit)])
        with-explicit (reduce (fn [m k] (assoc m k value)) excerpts explicit-keys)
        sid (:source_id cit)]
    (if (and (some? sid) (not (contains? with-explicit sid)))
      (assoc with-explicit sid value)
      with-explicit)))

(defn- resolve-transclude-excerpts
  [proj store parsers base-excerpts lenient?]
  (let [sources (:sources proj)
        max-ignore-span-chars (get-in (:config proj) [:limits :max_ignore_span_chars])
        overlay-opts {:profiles (:profiles proj)
                      :base-profiles (get-in (:config proj) [:drift :profiles])
                      :max-ignore-span-chars max-ignore-span-chars}
        transcludes (filter #(and (= :transclude (:mode %))
                                  (not (#{:omitted :rejected :superseded} (:disposition %))))
                            (:all-citations proj))]
    (if (or (nil? store) (empty? transcludes))
      (result/ok (or base-excerpts {}))
      (reduce (fn [acc cit]
                (result/let-ok [excerpts acc]
                  (let [primary-key (or (:id cit) (:citation_id cit) (:source_id cit))]
                    (if (and (some? primary-key) (contains? excerpts primary-key))
                      (result/ok excerpts)
                      (let [overlay-res (drift/merge-source-overlay (when (seq sources) sources) cit overlay-opts)]
                        (if (result/err? overlay-res)
                          (result/ok excerpts)
                          (let [overlay (:value overlay-res)
                                raw (store (:source_id overlay) (:path overlay) overlay)]
                            (if (or (nil? raw)
                                    (and (nil? (:span overlay))
                                         (nil? (:output_scope overlay))))
                              (result/ok excerpts)
                              (let [anchor-res (anchor/resolve-anchor
                                                raw
                                                (select-keys overlay [:output_scope :container :span])
                                                (cond-> {:parsers parsers
                                                         :max-ignore-span-chars max-ignore-span-chars}
                                                  (seq (get-in overlay [:effective_policy :ignore_spans]))
                                                  (assoc :ignore-spans (get-in overlay [:effective_policy :ignore_spans]))))]
                                (cond
                                  (result/ok? anchor-res)
                                  (result/ok (assoc-excerpt-keys excerpts cit (:quote (:value anchor-res))))

                                  lenient?
                                  (result/ok (assoc-excerpt-keys excerpts cit
                                                                 (or (:quote cit) (:pinned_text cit) "")))

                                  :else anchor-res))))))))))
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
           parsers (resolve-parsers opts)
           store (adapt-source-store (:source-store opts))
           show-private (resolve-show-private config opts)]
       (result/let-ok [excerpts (resolve-transclude-excerpts proj store parsers (:excerpts opts) lenient-excerpts?)
                       :let [base-opts {:excerpts excerpts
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
                                        :parser parser}]
                       pass1 (compose/assemble (:ir proj) base-opts)
                       synth-res (synth/verify-lock (:synth_nodes pass1)
                                                    (:synth-lock proj)
                                                    {:sources (:sources proj)
                                                     :witnesses (:witnesses proj)
                                                     :show-private show-private})
                       ledger-results (evaluate-project-ledgers proj opts)
                       assembled (if (and (seq (:synth_nodes pass1))
                                          (or (seq (:outputs synth-res)) require-synth?))
                                   (compose/assemble (:ir proj)
                                                     (assoc base-opts
                                                            :synth-outputs (:outputs synth-res)
                                                            :require-synth? (boolean require-synth?)))
                                   (result/ok pass1))]
         (result/ok
          (assoc assembled
                 :works (:works proj)
                 :sources (:sources proj)
                 :witnesses (:witnesses proj)
                 :synth synth-res
                 :ledgers ledger-results)))))))

(defn compose
  "Deterministically composes the project's IR tree with `:leaf-handlers`,
  `:node-classifier`, offline `synth.lock.json` verification, and evaluated
  observation ledgers (zero implicit I/O)."
  ([project]
   (compose project {}))
  ([project opts]
   (with-project project opts
     #(assemble-with-synth % opts (boolean (:require-synth? opts))))))

(defn build
  "Composes and emits the deterministic `{relative-path -> utf8-content}` map
  using `:primary-output`, `:emit-primary?`, `:emit-rationale?`,
  `:emit-provenance?`, and `:projectors` without writing to disk."
  ([project]
   (build project {}))
  ([project opts]
   (with-project project opts
     (fn [proj]
       (let [show-private (resolve-show-private (:config proj) opts)
             require-synth? (if (contains? opts :require-synth?)
                              (boolean (:require-synth? opts))
                              true)
             emit-opts (medley/assoc-some {:primary-output (:primary-output opts)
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
                                          :rationale-path (:rationale-path opts)
                                          :provenance-path (:provenance-path opts))
             has-ir? (some? (:ir proj))]
         (result/let-ok [resolved-ctx (if has-ir?
                                        (assemble-with-synth proj opts require-synth?)
                                        (result/map-ok (evaluate-project-ledgers proj opts)
                                                       #(empty-project-context proj %)))
                         files (emit/emit resolved-ctx
                                          (cond-> emit-opts
                                            (not has-ir?) (assoc :emit-primary? false)))]
           (result/ok {:files files
                       :context resolved-ctx
                       :synth (:synth resolved-ctx)
                       :ledgers (:ledgers resolved-ctx)})))))))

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
   (with-project project opts
     (fn [proj]
       (result/let-ok [resolved-ctx (assemble-with-synth proj opts false true)
                       :let [nodes (filter-synth-nodes (:synth_nodes resolved-ctx) (:node-ids opts))
                             show-private (resolve-show-private (:config proj) opts)]
                       plan (synth/plan-synthesis nodes
                                                  (:synth-lock proj)
                                                  {:sources (:sources proj)
                                                   :witnesses (:witnesses proj)
                                                   :previous-inputs (or (:previous-inputs opts) {})
                                                   :show-private show-private})]
         (result/ok (scrub-for-project proj plan show-private)))))))

(defn synth-lock
  "Runs the caller-supplied `:synthesizer` adapter for non-`:fresh` (or
  `:force? true`) `synthesize` nodes and returns the updated validated lock
  map plus canonical RFC 8785 JCS `:lock-json`."
  ([project]
   (synth-lock project {}))
  ([project opts]
   (with-project project opts
     (fn [proj]
       (result/let-ok [resolved-ctx (assemble-with-synth proj opts false)
                       :let [nodes (filter-synth-nodes (:synth_nodes resolved-ctx) (:node-ids opts))
                             show-private (resolve-show-private (:config proj) opts)]
                       res (synth/run-synthesis nodes
                                                (:synth-lock proj)
                                                (:synthesizer opts)
                                                {:sources (:sources proj)
                                                 :witnesses (:witnesses proj)
                                                 :force? (boolean (:force? opts))
                                                 :show-private show-private})]
         (let [scrubbed (scrub-for-project proj res show-private)]
           (result/ok (assoc scrubbed :lock-json (synth/canonical-lock-json (:lock scrubbed))))))))))

(defn- ledger-has-failure?
  [ledger-res strict?]
  (let [summary (:summary ledger-res)]
    (or (pos? (:changed summary 0))
        (pos? (:expired summary 0))
        (and strict? (pos? (:inconclusive summary 0))))))

(def ^:private drift-failure-status-order
  [:quote-drift :context-drift :ambient-update :unanchored :fresh])

(defn verify
  "Runs full offline verification across the provenance graph, 4-state citation
  drift, `:watch` gaps, `synth.lock.json` freshness, unused witnesses,
  observation ledgers, and pure verification policy checks with deterministic
  `:as-of` injection and universal `citena.privacy` redaction.

  Options:
  - `:strict?` — escalate `context-drift`, `:watch` gaps, `inconclusive` ledger rows, and `:warning` policy findings (including unused witnesses) to failure.
  - `:skip-drift?` / `:graph-only?` — skip citation drift checks against `:source-store` while keeping schema, graph, `:watch`, synth, unused-witness, ledger, and policy checks active.
  - `:public-only?` — enable the built-in `require_public` policy gate rejecting `local_file` and non-public (`private: true`, `copyrighted: true`, or non-`public` `:visibility`) witnesses with `:policy/non-public-witness` findings.
  - `:policy-checks` — optional sequence of pure check functions `(fn [graph drift-report ledger-report opts] -> [{:code :severity :message :path}])`."
  ([project]
   (verify project {}))
  ([project opts]
   (with-project project opts
     (fn [proj]
       (let [config (:config proj)
             strict? (resolve-strict? config opts)
             show-private (resolve-show-private config opts)
             skip-drift? (boolean (or (:skip-drift? opts) (:graph-only? opts)))
             drift-report (eval-project-drift
                           proj opts
                           {:citations (when skip-drift? [])
                            :strict? strict?
                            :show-private show-private})
             flat-ir-nodes (when-let [ir-doc (:ir proj)]
                             (map :node (ir/flatten-nodes ir-doc)))
             unused (graph/unused-witnesses
                     (:graph proj)
                     {:show-private show-private
                      :ledgers (:ledgers proj)
                      :extra-citations (get-in proj [:ir :citations])
                      :extra-source-ids (keep :source_id flat-ir-nodes)
                      :extra-witness-ids (keep :witness_id flat-ir-nodes)})]
         (result/let-ok [{:keys [synth ledgers]}
                         (if (some? (:ir proj))
                           (assemble-with-synth proj opts false true)
                           (result/map-ok (evaluate-project-ledgers proj opts)
                                          #(empty-project-context proj %)))
                         policy-res
                         (policy/evaluate-policies
                          (:graph proj)
                          drift-report
                          ledgers
                          {:config config
                           :strict? strict?
                           :show-private show-private
                           :public-only? (true? (:public-only? opts))
                           :synth synth
                           :unused-witnesses unused
                           :extra-citations (get-in proj [:ir :citations])
                           :policy-checks (:policy-checks opts)})]
           (let [stale-code-ref? (boolean (some #(contains? #{:stale :missing}
                                                            (get-in % [:code_ref_status :status]))
                                                (:results drift-report)))
                 failed-drift-statuses (into #{}
                                             (keep #(when (and (:failed %)
                                                               (not (and (= :fresh (:status %))
                                                                         (contains? #{:stale :missing}
                                                                                    (get-in % [:code_ref_status :status])))))
                                                      (:status %)))
                                             (:results drift-report))
                 watch-gaps? (and strict? (pos? (get-in drift-report [:summary :watch_gaps] 0)))
                 drift-failed? (or (pos? (get-in drift-report [:summary :failed] 0)) watch-gaps?)
                 synth-failed? (not (true? (:fresh? synth)))
                 ledger-failed? (boolean (some #(ledger-has-failure? % strict?) ledgers))
                 policy-failed? (true? (:failed? policy-res))
                 failing-policy-codes (:failing_codes policy-res)
                 unused-failed? (boolean (some #{:policy/unused-witness} failing-policy-codes))
                 other-policy-codes (filterv #(not= :policy/unused-witness %) failing-policy-codes)
                 passed? (not (or drift-failed? synth-failed? ledger-failed? policy-failed?))
                 extra-failure-checks
                 [[:stale-code-ref stale-code-ref?]
                  [:watch-gaps watch-gaps?]
                  [:stale-synth synth-failed?]
                  [:ledger-changed (boolean (some #(pos? (get-in % [:summary :changed] 0)) ledgers))]
                  [:ledger-expired (boolean (some #(pos? (get-in % [:summary :expired] 0)) ledgers))]
                  [:ledger-inconclusive (and strict? (boolean (some #(pos? (get-in % [:summary :inconclusive] 0)) ledgers)))]
                  [:unused-witnesses unused-failed?]]
                 failures (into (into (filterv failed-drift-statuses drift-failure-status-order)
                                      (keep (fn [[code failed?]] (when failed? code)))
                                      extra-failure-checks)
                                other-policy-codes)
                 payload {:passed? passed?
                          :strict? strict?
                          :drift_skipped? skip-drift?
                          :exit_code (if passed? 0 1)
                          :failures failures
                          :policy_findings (:findings policy-res)
                          :unused_witnesses unused
                          :drift drift-report
                          :synth synth
                          :ledgers ledgers}]
             (result/ok
              (scrub-for-project proj
                                 (privacy/redact-provenance payload {:show-private show-private})
                                 show-private)))))))))

(defn provenance
  "Executes provenance queries (`:report`, `:clusters`, `:frontier`, or
  `:blast-radius`) against the validated project graph, redacting private
  witnesses unless `:show-private true`."
  ([project]
   (provenance project {}))
  ([project opts]
   (with-project project opts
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
           (result/let-ok [ctx (if (some? (:ir proj))
                                 (assemble-with-synth proj opts false)
                                 (result/map-ok (evaluate-project-ledgers proj opts)
                                                #(empty-project-context proj %)))
                           valid-report (emit-prov/validate-report
                                         (emit-prov/build-report ctx redact-opts))]
             (result/ok {:report valid-report
                         :json (emit-prov/render-report valid-report)}))

           (result/err :api/unknown-query
                       (str "Unsupported provenance query: " (pr-str query))
                       [:query])))))))

(defn pairs
  "Returns deterministic claim-versus-pinned-source review pairs redacted via
  `citena.privacy` unless `:show-private true`."
  ([project]
   (pairs project {}))
  ([project opts]
   (with-project project opts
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
     (result/ok (schema/export-json-schemas (medley/assoc-some {:registry registry}
                                                               :exports exports))))))

(defn bundle-schema
  "Resolves canonical offline `urn:citena:schema:` references inside
  `consumer-schema` (a schema map or JSON string) into a single deterministic,
  self-contained Draft 2020-12 JSON Schema `{:schema map :json pretty-json}`."
  ([consumer-schema]
   (bundle-schema consumer-schema {}))
  ([consumer-schema opts]
   (let [parsed-res (cond
                      (map? consumer-schema) (result/ok consumer-schema)
                      (string? consumer-schema) (manifests/parse-json-string consumer-schema [:input])
                      :else (result/err :schema/invalid-input
                                        "Consumer schema must be a JSON object map or JSON string"
                                        [:input]))]
     (result/bind parsed-res
                  #(schema/bundle-schema
                    %
                    (medley/assoc-some {:registry (resolve-registry opts)}
                                       :closure-mode (:closure-mode opts)))))))

(defn inspect-source
  "Inspects offline UTF-8 `doc-input` (bytes or string) without filesystem or
  network I/O, listing addressable Markdown AST containers, matched
  `html_element` occurrences with per-selector `exclude` match counts, or
  projected `local_cli` `output_scope` slices alongside `file_sha256`,
  optional `container_exact_sha256`/`container_norm_sha256`, and
  `snapshot_sha256` metadata."
  ([doc-input]
   (inspect-source doc-input {}))
  ([doc-input opts]
   (pin/inspect-source doc-input (assoc opts :parsers (resolve-parsers opts)))))

(defn pin
  "Deterministically pins a single unambiguous citation against offline UTF-8
  `doc-input` (bytes or string) across Markdown AST containers, raw HTML
  `html_element` + `exclude` containers, `local_cli` `output_scope`
  projections, whole-file anchors, and `mode: absence` citations.

  Validates the emitted map against `:citena/Citation` and round-trip verifies
  `:fresh` (`:unchanged`) via `citena.drift/evaluate-citation` before returning
  `{:ok true :value {:citation ... :resolved ... :inspect ... :snapshot_sha256 ...}}`."
  ([doc-input spec]
   (pin doc-input spec {}))
  ([doc-input spec opts]
   (pin/pin doc-input spec (assoc opts :parsers (resolve-parsers opts)))))

(defn check-snapshot
  "Evaluates offline candidate UTF-8 bytes (`candidate-input`) for
  `(source-id, path)` against the project's pinned citations (or source-level
  default `container` / `output_scope` when zero citations yet reference that
  file) under the effective volatility policy, returning a validated and
  `citena.privacy`-redacted `:citena/SnapshotCheckReport` inside a
  `citena.result` envelope."
  ([project candidate-input]
   (check-snapshot project candidate-input {}))
  ([project candidate-input opts]
   (with-project project opts
     (fn [proj]
       (let [config (:config proj)
             show-private (resolve-show-private config opts)
             res (snapshot/check-snapshot
                  {:sources (:sources proj)
                   :citations (:all-citations proj)
                   :profiles (:profiles proj)
                   :base-profiles (get-in config [:drift :profiles])}
                  candidate-input
                  (medley/assoc-some {:source-id (:source-id opts)
                                      :kernel-only? (boolean (:kernel-only? opts))
                                      :source-store (adapt-source-store (:source-store opts))
                                      :show-private show-private
                                      :max-file-bytes (get-in config [:limits :max_file_bytes])
                                      :max-ast-nodes (get-in config [:limits :max_ast_nodes])
                                      :max-ignore-span-chars (get-in config [:limits :max_ignore_span_chars])
                                      :parsers (resolve-parsers opts)}
                                     :path (:path opts)))]
         (result/map-ok res #(scrub-for-project proj % show-private)))))))

(defn route-url
  "Resolves `url` strictly offline against the 3-layer route table
  (`shipped` -> `:user-routes` -> `:project-routes`, or explicit `:routes`),
  returning a `citena.result` envelope with `{:route_id :layer :provider
  :witness_kind :params :presentation_url :target :private}`.

  Redacts private routes unless `:show-private true`."
  ([url]
   (route-url url {}))
  ([url opts]
   (let [proj (:project opts)
         proj-routes (or (:project-routes opts)
                         (get-in proj [:config :routes])
                         (get-in proj [:defaults :routes])
                         (get-in proj [:defaults "routes"]))
         route-opts (medley/assoc-some
                     (select-keys opts [:routes :user-routes :show-private :redacted-path-placeholder])
                     :project-routes proj-routes)]
     (result/bind (routes/resolve-route-table route-opts)
                  #(routes/match-url % url route-opts)))))
