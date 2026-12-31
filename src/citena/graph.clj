(ns citena.graph
  "Pure provenance graph validator and deterministic query engine over immutable
  `Work`, `Witness`, `sources.yaml`, and composition-node maps.

  All query outputs attach resolved witness visibility metadata and pass
  through `citena.privacy/redact-provenance` unless `:show-private true`."
  (:require
   [citena.dag :as dag]
   [citena.graph.query :as query]
   [citena.policy :as policy]
   [citena.provider :as provider]
   [citena.result :as result]
   [citena.schema :as schema]
   [clojure.set :as set]
   [clojure.string :as string]
   [medley.core :as medley]))

(def ^:private strict-citation-required-statuses
  #{:verified :partial})

(def ^:private absence-forbidden-statuses
  #{:verified :unverified})

(def ^:private node-schema-fields
  [[:origin :citena/Origin]
   [:disposition :citena/Disposition]
   [:verification_status :citena/VerificationStatus]
   [:reasons :citena/Reasons]])

(defn- non-empty-string?
  [x]
  (and (string? x) (pos? (count x))))

(defn- validate-trace-targets
  [v path]
  (cond
    (nil? v) []
    (not (vector? v))
    [(result/error :graph/invalid-id-list
                   "Expected a vector of target ID strings or epistemic edge maps"
                   path)]

    :else
    (into []
          (mapcat (fn [[idx item]]
                    (let [res (schema/validate :citena/TraceTarget item)]
                      (when (result/err? res)
                        (result/errors-at res (conj path idx))))))
          (map-indexed vector v))))

(defn- check-dangling-trace-targets
  [entries known-set code msg-prefix base-path]
  (into []
        (keep-indexed (fn [i entry]
                        (when-let [id (query/trace-entry->target-id entry)]
                          (when-not (contains? known-set id)
                            (result/error code
                                          (str msg-prefix id)
                                          (if (map? entry)
                                            (conj base-path i :to)
                                            (conj base-path i)))))))
        entries))

(defn- validate-id-vector
  [v path]
  (cond
    (nil? v) []
    (not (vector? v))
    [(result/error :graph/invalid-id-list
                   "Expected a vector of non-empty string IDs"
                   path)]

    :else
    (into []
          (keep-indexed (fn [idx item]
                          (when-not (non-empty-string? item)
                            (result/error :graph/invalid-id
                                          "ID must be a non-empty string"
                                          (conj path idx)))))
          v)))

(defn normalize-source-witness
  "Returns `witness` with `:witness_id` defaulted to `source-id` when omitted."
  [source-id witness]
  (if (and (map? witness) (not (contains? witness :witness_id)))
    (assoc witness :witness_id source-id)
    witness))

(defn- collect-witnesses
  "Collects all witnesses from `:sources` entries (defaulting omitted
  `:witness_id` to `source_id`) and optional `:witnesses`, returning
  `{:witnesses {id witness} :errors [...]}`."
  [sources top-witnesses]
  (let [record-witness (fn [{:keys [witnesses errors]} w path]
                         (let [wid (:witness_id w)]
                           (cond
                             (not (and (map? w) (non-empty-string? wid)))
                             {:witnesses witnesses :errors errors}

                             (and (contains? witnesses wid)
                                  (not= (get witnesses wid) w))
                             {:witnesses witnesses
                              :errors (conj errors
                                            (result/error :graph/duplicate-witness-id
                                                          (str "Conflicting witness definitions for witness_id " wid)
                                                          path))}

                             :else
                             {:witnesses (assoc witnesses wid w)
                              :errors errors})))
        from-sources (reduce (fn [acc source-id]
                               (let [entry (get sources source-id)
                                     w (normalize-source-witness source-id (:witness entry))]
                                 (record-witness acc
                                                 w
                                                 [:sources source-id :witness])))
                             {:witnesses {} :errors []}
                             (sort (keys sources)))
        from-top (reduce (fn [acc wid]
                           (let [w (get top-witnesses wid)]
                             (cond-> (record-witness acc w [:witnesses wid])
                               (and (map? w)
                                    (some? (:witness_id w))
                                    (not= wid (:witness_id w)))
                               (update :errors conj
                                       (result/error :graph/witness-id-mismatch
                                                     (str "Witness map key " wid " does not match witness_id " (:witness_id w))
                                                     [:witnesses wid :witness_id])))))
                         from-sources
                         (sort (keys top-witnesses)))]
    from-top))

(defn- index-graph
  [graph]
  (let [works (if (map? (:works graph)) (:works graph) {})
        profiles (if (map? (:profiles graph)) (:profiles graph) {})
        base-profiles (:base-profiles graph)
        max-ignore-span-chars (:max-ignore-span-chars graph)
        all-profiles (policy/combine-profiles base-profiles profiles)
        sources (if (map? (:sources graph)) (:sources graph) {})
        top-witnesses (if (map? (:witnesses graph)) (:witnesses graph) {})
        nodes (if (map? (:nodes graph)) (:nodes graph) {})
        {:keys [witnesses errors]} (collect-witnesses sources top-witnesses)]
    {:works works
     :profiles profiles
     :base-profiles base-profiles
     :max-ignore-span-chars max-ignore-span-chars
     :all-profiles all-profiles
     :sources sources
     :top-witnesses top-witnesses
     :witnesses witnesses
     :witness-errors errors
     :nodes nodes
     :ledgers (:ledgers graph)}))

(defn- overlay-citation
  "Overlays claim-level `citation` fields over `source-entry` (and its
  `witness`), dropping inherited hash tiers invalidated by overridden `:path`,
  `:output_scope`, `:container`, `:span`, or extraction-affecting
  `:check_policy` / `:inherit_exclude` rules, and returning a resolved map with
  `:anchor` when anchor fields are present."
  ([source-entry witness work citation]
   (overlay-citation source-entry witness work citation nil nil))
  ([source-entry witness work citation source-policy citation-policy]
   (let [base-path (if (contains? source-entry :path)
                     (:path source-entry)
                     (:path witness))
         path (if (contains? citation :path)
                (:path citation)
                base-path)
         path-changed? (and (contains? citation :path)
                            (not= (:path citation) base-path))
         base-output-scope (:output_scope source-entry)
         output-scope (if (contains? citation :output_scope)
                        (:output_scope citation)
                        base-output-scope)
         output-scope-changed? (and (contains? citation :output_scope)
                                    (not= (:output_scope citation) base-output-scope))
         container (if (contains? citation :container)
                     (:container citation)
                     (:container source-entry))
         container-changed? (and (contains? citation :container)
                                 (not= (:container citation) (:container source-entry)))
         extraction-changed? (and (some? source-policy)
                                  (some? citation-policy)
                                  (not= (policy/extraction-policy (:container source-entry) source-policy)
                                        (policy/extraction-policy container citation-policy)))
         span (if (contains? citation :span)
                (:span citation)
                (:span source-entry))
         span-changed? (and (contains? citation :span)
                            (not= (:span citation) (:span source-entry)))
         inherited-hashes (cond-> (:hashes source-entry)
                            path-changed? (dissoc :file_sha256
                                                  :container_exact_sha256
                                                  :container_norm_sha256
                                                  :quote_sha256)
                            (or output-scope-changed? container-changed? extraction-changed?)
                            (dissoc :container_exact_sha256
                                    :container_norm_sha256
                                    :quote_sha256)
                            span-changed? (dissoc :quote_sha256))
         merged-hashes (merge inherited-hashes (:hashes citation))
         hashes (when (seq merged-hashes) merged-hashes)
         anchor (medley/assoc-some {:source_id (:source_id citation)}
                                   :path path
                                   :output_scope output-scope
                                   :container container
                                   :span span
                                   :hashes hashes)]
     (-> citation
         (medley/assoc-some :path path
                            :output_scope output-scope
                            :container container
                            :span span
                            :hashes hashes
                            :witness witness
                            :work_id (:work_id witness)
                            :work work
                            :effective_policy citation-policy)
         (assoc :anchor anchor)))))

(defn- resolve-citation-with-index
  [{:keys [works sources all-profiles max-ignore-span-chars]} citation]
  (let [source-id (:source_id citation)
        entry (get sources source-id)
        cit-status (:verification_status citation)]
    (cond
      (nil? entry)
      (result/err :graph/dangling-source-id
                  (str "Unknown source_id: " source-id)
                  [:source_id])

      (and (= :absence (:mode citation))
           (contains? absence-forbidden-statuses cit-status))
      (result/err :graph/invalid-absence-mode
                  (str "Citation with mode absence is invalid for verification_status "
                       (name cit-status))
                  [:mode])

      :else
      (let [src-pol-res (policy/resolve-effective-policy
                         {:all-profiles all-profiles
                          :source-entry entry
                          :citation nil
                          :max-ignore-span-chars max-ignore-span-chars})
            cit-pol-res (result/bind
                         src-pol-res
                         (fn [_]
                           (policy/resolve-effective-policy
                            {:all-profiles all-profiles
                             :source-entry entry
                             :citation citation
                             :max-ignore-span-chars max-ignore-span-chars})))]
        (if (result/err? cit-pol-res)
          cit-pol-res
          (let [source-policy (:value src-pol-res)
                citation-policy (:value cit-pol-res)
                witness (normalize-source-witness source-id (:witness entry))
                work (when-let [wid (:work_id witness)]
                       (get works wid))
                resolved (overlay-citation entry witness work citation source-policy citation-policy)
                anchor (:anchor resolved)
                anchor-result (cond
                                (and (or (contains? anchor :span)
                                         (contains? anchor :output_scope)
                                         (some? (get-in anchor [:container :refinedBy])))
                                     (contains? anchor :hashes))
                                (schema/validate :citena/Anchor anchor)

                                (contains? anchor :hashes)
                                (schema/validate :citena/SourceEntry
                                                 (-> (select-keys anchor [:path :output_scope :container :span :hashes])
                                                     (assoc :witness witness)))

                                :else
                                (result/ok anchor))]
            (if (result/err? anchor-result)
              (result/map-error-path anchor-result [:anchor])
              (policy/validate-citation-policy resolved citation-policy
                                               {:max-ignore-span-chars max-ignore-span-chars}))))))))

(def ^:private graph-map-fields
  [[:works :graph/invalid-works "works must be a map"]
   [:sources :graph/invalid-sources "sources must be a map"]
   [:witnesses :graph/invalid-witnesses "witnesses must be a map"]
   [:nodes :graph/invalid-nodes "nodes must be a map"]])

(defn- check-dangling-ids
  [ids known-set code msg-prefix base-path]
  (into []
        (keep-indexed (fn [i id]
                        (when-not (contains? known-set id)
                          (result/error code (str msg-prefix id) (conj base-path i)))))
        ids))

(defn- validate-works
  [works]
  (into []
        (mapcat (fn [work-id]
                  (let [work (get works work-id)
                        schema-errs (result/errors-at (schema/validate :citena/Work work)
                                                      [:works work-id])
                        key-err (when (and (map? work)
                                           (some? (:work_id work))
                                           (not= work-id (:work_id work)))
                                  [(result/error :graph/work-id-mismatch
                                                 (str "Work map key " work-id " does not match work_id " (:work_id work))
                                                 [:works work-id :work_id])])]
                    (concat schema-errs key-err))))
        (sort (keys works))))

(defn- resolve-providers-map
  [graph opts]
  (let [merged-providers (merge (:providers graph) (:providers opts))
        res (provider/resolve-providers
             (cond-> {}
               (seq (:user-providers opts)) (assoc :user-providers (:user-providers opts))
               (seq merged-providers) (assoc :providers merged-providers)))]
    (if (result/ok? res)
      (:value res)
      (provider/shipped-provider-descriptors))))

(defn- validate-code-ref
  [sources witness providers-map base-path]
  (if-let [code-ref (:code_ref witness)]
    (let [target-id (:source_id code-ref)
          target-entry (get sources target-id)
          target-witness (:witness target-entry)
          target-kind (:kind target-witness)]
      (cond
        (nil? target-entry)
        [(result/error :graph/dangling-code-ref
                       (str "code_ref references unknown source_id: " target-id)
                       (conj base-path :code_ref :source_id))]

        (not (provider/code-ref-target? target-witness providers-map))
        [(result/error :graph/invalid-code-ref-target
                       (str "code_ref target source " target-id
                            " must reference a code_ref_target provider/witness (got "
                            (or (provider/provider-id-for-witness target-witness)
                                (if target-kind (name target-kind) "nil"))
                            ")")
                       (conj base-path :code_ref :source_id))]

        :else []))
    []))

(defn- validate-sources
  [works sources all-profiles max-ignore-span-chars providers-map]
  (into []
        (mapcat (fn [source-id]
                  (let [entry (get sources source-id)
                        schema-errs (result/errors-at (schema/validate :citena/SourceEntry entry)
                                                      [:sources source-id])
                        wid (get-in entry [:witness :work_id])
                        work-err (when (and (some? wid) (not (contains? works wid)))
                                   [(result/error :graph/dangling-work-id
                                                  (str "Witness references unknown work_id: " wid)
                                                  [:sources source-id :witness :work_id])])
                        code-ref-errs (when (empty? schema-errs)
                                        (validate-code-ref sources (:witness entry) providers-map
                                                           [:sources source-id :witness]))
                        profile-name (:profile entry)
                        profile-err (when (and (string? profile-name)
                                               (not (contains? all-profiles profile-name)))
                                      [(result/error :graph/unknown-profile
                                                     (str "Source " source-id " references unknown profile: " profile-name)
                                                     [:sources source-id :profile])])
                        span-bound-errs (when (empty? schema-errs)
                                          (policy/validate-ignore-spans-bounds
                                           (get-in entry [:check_policy :ignore_spans])
                                           max-ignore-span-chars
                                           [:sources source-id :check_policy :ignore_spans]))]
                    (concat schema-errs work-err code-ref-errs profile-err span-bound-errs))))
        (sort (keys sources))))

(defn- validate-top-witnesses
  [works sources top-witnesses providers-map]
  (into []
        (mapcat (fn [witness-id]
                  (let [w (get top-witnesses witness-id)
                        schema-errs (result/errors-at (schema/validate :citena/Witness w)
                                                      [:witnesses witness-id])
                        wid (:work_id w)
                        work-err (when (and (some? wid) (not (contains? works wid)))
                                   [(result/error :graph/dangling-work-id
                                                  (str "Witness references unknown work_id: " wid)
                                                  [:witnesses witness-id :work_id])])
                        code-ref-errs (when (empty? schema-errs)
                                        (validate-code-ref sources w providers-map [:witnesses witness-id]))]
                    (concat schema-errs work-err code-ref-errs))))
        (sort (keys top-witnesses))))

(defn- known-target-ids
  [{:keys [works sources witnesses nodes]}]
  (set/union (set (keys works))
             (set (keys sources))
             (set (keys witnesses))
             (set (keys nodes))))

(defn- validate-verification-status
  [node-id node citations strict?]
  (let [status (:verification_status node)
        has-citations? (boolean (seq citations))
        status-errs
        (cond
          (and strict?
               (contains? strict-citation-required-statuses status)
               (not has-citations?))
          [(result/error :graph/missing-citations
                         (str "Node " node-id " with verification_status " (name status)
                              " requires at least one structured citation")
                         [:nodes node-id :citations])]

          (and (= :unverified status) has-citations?)
          [(result/error :graph/unexpected-citations
                         (str "Node " node-id " with verification_status unverified must not include fabricated citations")
                         [:nodes node-id :citations])]

          :else [])
        absence-errs
        (if (and has-citations? (contains? absence-forbidden-statuses status))
          (into []
                (keep-indexed
                 (fn [ci citation]
                   (when (and (map? citation)
                              (= :absence (:mode citation))
                              (not (contains? absence-forbidden-statuses
                                              (:verification_status citation))))
                     (result/error :graph/invalid-absence-mode
                                   (str "Node " node-id " with verification_status " (name status)
                                        " cannot use mode absence citations")
                                   [:nodes node-id :citations ci :mode]))))
                citations)
          [])]
    (into status-errs absence-errs)))

(defn- validate-node
  [idx-map strict? node-id]
  (let [{:keys [witnesses]} idx-map
        all-targets (known-target-ids idx-map)
        node (get (:nodes idx-map) node-id)]
    (if-not (map? node)
      {:errors [(result/error :graph/invalid-node
                              "Node entry must be a map"
                              [:nodes node-id])]
       :resolved []}
      (let [id-mismatch-err (when (and (some? (:id node)) (not= node-id (:id node)))
                              [(result/error :graph/node-id-mismatch
                                             (str "Node map key " node-id " does not match id " (:id node))
                                             [:nodes node-id :id])])
            field-errs (into []
                             (mapcat (fn [[field schema-key]]
                                       (if (contains? node field)
                                         (result/errors-at (schema/validate schema-key (get node field))
                                                           [:nodes node-id field])
                                         [])))
                             node-schema-fields)
            trace-vec-errs (validate-trace-targets (:traces_to node) [:nodes node-id :traces_to])
            dangling-trace-errs (if (empty? trace-vec-errs)
                                  (check-dangling-trace-targets (:traces_to node) all-targets
                                                                :graph/dangling-trace-id
                                                                "traces_to references unknown id: "
                                                                [:nodes node-id :traces_to])
                                  [])
            w-vec-errs (validate-id-vector (:witness_ids node) [:nodes node-id :witness_ids])
            dangling-w-errs (if (empty? w-vec-errs)
                              (check-dangling-ids (:witness_ids node) witnesses
                                                  :graph/dangling-witness-id
                                                  "Unknown witness_id: "
                                                  [:nodes node-id :witness_ids])
                              [])
            alt-errs (if (contains? node :rejected_alternatives)
                       (let [alts (:rejected_alternatives node)]
                         (if-not (vector? alts)
                           [(result/error :graph/invalid-rejected-alternatives
                                          "rejected_alternatives must be a vector"
                                          [:nodes node-id :rejected_alternatives])]
                           (into []
                                 (mapcat (fn [[i alt]]
                                           (let [alt-path [:nodes node-id :rejected_alternatives i]
                                                 res (schema/validate :citena/RejectedAlternative alt)]
                                             (if (result/err? res)
                                               (result/errors-at res alt-path)
                                               (check-dangling-ids (:witness_ids alt) witnesses
                                                                   :graph/dangling-witness-id
                                                                   "Rejected alternative references unknown witness_id: "
                                                                   (conj alt-path :witness_ids))))))
                                 (map-indexed vector alts))))
                       [])
            raw-citations (:citations node)
            status-errs (if (or (nil? raw-citations) (vector? raw-citations))
                          (validate-verification-status node-id node raw-citations strict?)
                          [])
            citation-outcome (cond
                               (nil? raw-citations) {:errors [] :resolved []}
                               (not (vector? raw-citations))
                               {:errors [(result/error :graph/invalid-citations
                                                       "citations must be a vector"
                                                       [:nodes node-id :citations])]
                                :resolved []}
                               :else
                               (reduce (fn [acc [ci citation]]
                                         (let [c-path [:nodes node-id :citations ci]
                                               c-res (schema/validate :citena/Citation citation)]
                                           (if (result/err? c-res)
                                             (update acc :errors into (result/errors-at c-res c-path))
                                             (let [c-trace-errs (check-dangling-trace-targets (:traces_to citation) all-targets
                                                                                              :graph/dangling-trace-id
                                                                                              "Citation traces_to references unknown id: "
                                                                                              (conj c-path :traces_to))
                                                   resolved-res (resolve-citation-with-index idx-map citation)]
                                               (if (result/err? resolved-res)
                                                 (update acc :errors into
                                                         (concat c-trace-errs
                                                                 (result/errors-at resolved-res c-path)))
                                                 (-> acc
                                                     (update :errors into c-trace-errs)
                                                     (update :resolved conj (:value resolved-res))))))))
                                       {:errors [] :resolved []}
                                       (map-indexed vector raw-citations)))]
        {:errors (vec (concat id-mismatch-err
                              field-errs
                              trace-vec-errs
                              dangling-trace-errs
                              w-vec-errs
                              dangling-w-errs
                              alt-errs
                              status-errs
                              (:errors citation-outcome)))
         :resolved (:resolved citation-outcome)}))))

(defn validate-graph
  "Validates a provenance graph map containing optional `:works`, `:sources`,
  `:witnesses`, and `:nodes`.

  Checks:
  - Closed Malli schemas for works, sources, witnesses, citations, and metadata.
  - Optional `work_id` resolution on witnesses (standalone witnesses allowed).
  - Citation `source_id` overlay resolution plus post-overlay `citena/Anchor`
    bidirectional `container` <-> `container_*_sha256` pairing.
  - Zero dangling work, source, witness, or `traces_to` IDs.
  - Acyclic `traces_to` DAG (reporting exact canonical cycle paths).
  - 4-state `verification_status` rules (`:verified` and `:partial` require
    citations when `:strict?` is true, default `true`; `:unverified` forbids
    citations; `:unsupported` allows zero or more citations).

  Returns a `citena.result` envelope with `:resolved_citations` attached per
  node on success."
  ([graph]
   (validate-graph graph {}))
  ([graph {:keys [strict?] :or {strict? true} :as opts}]
   (if-not (map? graph)
     (result/err :graph/invalid-input "Provenance graph must be a map")
     (let [{:keys [works profiles base-profiles max-ignore-span-chars all-profiles sources top-witnesses witnesses witness-errors nodes]
            :as idx-map}
           (index-graph graph)
           providers-map (resolve-providers-map graph opts)
           shape-errs (keep (fn [[field code msg]]
                              (when (and (contains? graph field) (not (map? (get graph field))))
                                (result/error code msg [field])))
                            graph-map-fields)
           profile-res (policy/validate-profiles (:profiles graph) base-profiles
                                                 {:max-ignore-span-chars max-ignore-span-chars})
           profile-errs (if (result/err? profile-res) (:errors profile-res) [])
           work-errs (validate-works works)
           source-errs (validate-sources works sources all-profiles max-ignore-span-chars providers-map)
           top-witness-errs (validate-top-witnesses works sources top-witnesses providers-map)
           node-outcomes (reduce (fn [acc node-id]
                                   (let [{:keys [errors resolved]} (validate-node idx-map strict? node-id)]
                                     (-> acc
                                         (update :errors into errors)
                                         (assoc-in [:resolved node-id] resolved))))
                                 {:errors [] :resolved {}}
                                 (sort (keys nodes)))
           cycle-errs (mapv (fn [cycle-path]
                              (assoc (result/error :graph/cycle
                                                   (str "Cycle detected in traces_to graph: "
                                                        (string/join " -> " cycle-path))
                                                   [:nodes (first cycle-path) :traces_to])
                                     :cycle cycle-path))
                            (dag/find-cycles (update-vals nodes query/node-trace-targets)))
           all-errors (vec (concat shape-errs
                                   profile-errs
                                   work-errs
                                   source-errs
                                   top-witness-errs
                                   witness-errors
                                   (:errors node-outcomes)
                                   cycle-errs))]
       (if (seq all-errors)
         (result/errors all-errors)
         (result/ok (-> graph
                        (assoc :works works
                               :profiles profiles
                               :sources sources
                               :witnesses witnesses
                               :nodes nodes
                               :resolved_citations (:resolved node-outcomes)))))))))

(defn author-clusters
  "Aggregates and ranks recurring canonical works and sources across included,
  omitted, rejected, and superseded items (plus `rejected_alternatives` and
  node-level `:witness_ids`).

  Returns `{:works [...] :sources [...]}` sorted deterministically by
  descending `:count`, descending `:item_count`, and ascending ID, redacted via
  `citena.privacy/redact-provenance` unless `:show-private true`."
  ([graph]
   (author-clusters graph {}))
  ([graph opts]
   (query/author-clusters (index-graph graph) opts)))

(defn first-party-frontier
  "Partitions local nodes into `:cited`, `:original`, and `:uncited` sorted
  node-ID vectors plus `:counts`.

  Explicit node `:origin` takes precedence; otherwise nodes with any
  `:citations`, `:traces_to`, or `:witness_ids` classify as `:cited` and
  nodes without provenance links classify as `:uncited`."
  ([graph]
   (first-party-frontier graph {}))
  ([graph opts]
   (query/first-party-frontier (index-graph graph) opts)))

(defn blast-radius
  "Computes the reverse transitive impact from any changed upstream `target-id`
  (work ID, source ID, witness ID, source file path, or node ID) to all
  affected works, sources, witnesses, composition nodes, dispositions, and
  rejected alternatives.

  Redacts private `local_file` path targets unless `:show-private true`."
  ([graph target-id]
   (blast-radius graph target-id {}))
  ([graph target-id opts]
   (query/blast-radius (index-graph graph) target-id opts)))

(defn claim-source-pairs
  "Emits deterministic structured claim-versus-pinned-source review pairs under
  `{:pairs [...]}` ordered by `[node_id citation_index]`.

  Each pair attaches its resolved `:witness` visibility metadata and passes
  through `citena.privacy/redact-provenance` unless `:show-private true`."
  ([graph]
   (claim-source-pairs graph {}))
  ([graph opts]
   (query/claim-source-pairs (index-graph graph) overlay-citation opts)))

(defn unused-witnesses
  "Returns a deterministic sorted vector of `{:source_id :witness_id :kind :witness}`
  entries for `sources.yaml` entries unreferenced by any node `:citations`,
  `:source_id`, `:witness_id`, `:traces_to`, `:witness_ids`,
  `:rejected_alternatives`, or observation ledgers, redacted through
  `citena.privacy/redact-provenance` unless `:show-private true`.

  Options:
  - `:ledgers` — sequence of observation ledger maps whose `:entries` `:witness_ids` count as live references.
  - `:extra-citations` — sequence of document-level citation maps whose `:source_id` values count as live references.
  - `:extra-source-ids` — sequence of additional referenced source IDs.
  - `:extra-witness-ids` — sequence of additional referenced witness IDs.
  - `:show-private` — disable private witness redaction when true."
  ([graph]
   (unused-witnesses graph {}))
  ([graph opts]
   (query/unused-witnesses (index-graph graph) opts)))
