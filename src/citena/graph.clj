(ns citena.graph
  "Pure provenance graph validator and deterministic query engine over immutable
  `Work`, `Witness`, `sources.yaml`, and composition-node maps.

  All query outputs attach resolved witness visibility metadata and pass
  through `citena.privacy/redact-provenance` unless `:show-private true`."
  (:require
   [citena.dag :as dag]
   [citena.defaults :as defaults]
   [citena.policy :as policy]
   [citena.privacy :as privacy]
   [citena.result :as result]
   [citena.schema :as schema]
   [clojure.set :as set]
   [clojure.string :as string]
   [medley.core :as medley]))

(def ^:private disposition-keys
  [:included :omitted :rejected :superseded])

(def ^:private disposition-id-fields
  {:included :included_ids
   :omitted :omitted_ids
   :rejected :rejected_ids
   :superseded :superseded_ids})

(def ^:private strict-citation-required-statuses
  #{:verified :partial})

(def ^:private absence-forbidden-statuses
  #{:verified :unverified})

(def ^:private node-schema-fields
  [[:origin :citena/Origin]
   [:disposition :citena/Disposition]
   [:verification_status :citena/VerificationStatus]
   [:reasons :citena/Reasons]])

(def ^:private lock-ref-specs
  [[:node_ids :nodes]
   [:nodes :nodes]
   [:source_ids :sources]
   [:sources :sources]
   [:witness_ids :witnesses]
   [:witnesses :witnesses]
   [:work_ids :works]
   [:works :works]
   [:traces_to :all]])

(defn- non-empty-string?
  [x]
  (and (string? x) (pos? (count x))))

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

(defn- extract-locks
  [graph]
  (cond
    (map? (:synthesis_locks graph)) (:synthesis_locks graph)
    (map? (:locks graph)) (:locks graph)
    :else {}))

(defn- collect-witnesses
  "Collects all witnesses from `:sources` entries and top-level `:witnesses`,
  returning `{:witnesses {id witness} :errors [...]}`."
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
                               (let [entry (get sources source-id)]
                                 (record-witness acc
                                                 (:witness entry)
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
        locks (extract-locks graph)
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
     :locks locks}))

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
         base-output-scope (if (contains? source-entry :output_scope)
                             (:output_scope source-entry)
                             (:output_scope witness))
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
                witness (:witness entry)
                work (when-let [wid (:work_id witness)]
                       (get works wid))
                resolved (overlay-citation entry witness work citation source-policy citation-policy)
                anchor (:anchor resolved)
                anchor-result (cond
                                (and (or (contains? anchor :span)
                                         (contains? anchor :output_scope))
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

(defn resolve-citation
  "Resolves a claim-level `citation` against `graph`'s `:sources`,
  `:witnesses`, and `:works` maps, returning `{:ok true :value resolved}` or a
  `citena.result` error when `source_id` is dangling or the overlaid anchor
  violates `citena.schema/validate :citena/Anchor` invariants."
  [graph citation]
  (resolve-citation-with-index (index-graph graph) citation))

(def ^:private graph-map-fields
  [[:works :graph/invalid-works "works must be a map"]
   [:sources :graph/invalid-sources "sources must be a map"]
   [:witnesses :graph/invalid-witnesses "witnesses must be a map"]
   [:nodes :graph/invalid-nodes "nodes must be a map"]
   [:synthesis_locks :graph/invalid-synthesis-locks "synthesis_locks must be a map"]
   [:locks :graph/invalid-locks "locks must be a map"]])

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

(def ^:private code-ref-allowed-witness-kinds
  #{:git_span :git_blob})

(defn- validate-code-ref
  [sources witness base-path]
  (if-let [code-ref (:code_ref witness)]
    (let [target-id (:source_id code-ref)
          target-entry (get sources target-id)
          target-kind (get-in target-entry [:witness :kind])]
      (cond
        (nil? target-entry)
        [(result/error :graph/dangling-code-ref
                       (str "code_ref references unknown source_id: " target-id)
                       (conj base-path :code_ref :source_id))]

        (not (contains? code-ref-allowed-witness-kinds target-kind))
        [(result/error :graph/invalid-code-ref-target
                       (str "code_ref target source " target-id
                            " must have witness kind git_span or git_blob (got "
                            (if target-kind (name target-kind) "nil") ")")
                       (conj base-path :code_ref :source_id))]

        :else []))
    []))

(defn- validate-sources
  [works sources all-profiles max-ignore-span-chars]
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
                                        (validate-code-ref sources (:witness entry)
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
  [works sources top-witnesses]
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
                                        (validate-code-ref sources w [:witnesses witness-id]))]
                    (concat schema-errs work-err code-ref-errs))))
        (sort (keys top-witnesses))))

(defn- known-target-ids
  [{:keys [works sources witnesses nodes]}]
  (set/union (set (keys works))
             (set (keys sources))
             (set (keys witnesses))
             (set (keys nodes))))

(defn- node-trace-targets
  [node]
  (let [direct (when (vector? (:traces_to node))
                 (filter non-empty-string? (:traces_to node)))
        from-citations (when (vector? (:citations node))
                         (mapcat (fn [c]
                                   (when (and (map? c) (vector? (:traces_to c)))
                                     (filter non-empty-string? (:traces_to c))))
                                 (:citations node)))]
    (vec (distinct (concat direct from-citations)))))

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
            trace-vec-errs (validate-id-vector (:traces_to node) [:nodes node-id :traces_to])
            dangling-trace-errs (if (empty? trace-vec-errs)
                                  (check-dangling-ids (:traces_to node) all-targets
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
                                             (let [c-trace-errs (check-dangling-ids (:traces_to citation) all-targets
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
  `:witnesses`, `:nodes`, and `:synthesis_locks` (or `:locks`).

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
  ([graph {:keys [strict?] :or {strict? true}}]
   (if-not (map? graph)
     (result/err :graph/invalid-input "Provenance graph must be a map")
     (let [{:keys [works profiles base-profiles max-ignore-span-chars all-profiles sources top-witnesses witnesses witness-errors nodes]
            :as idx-map}
           (index-graph graph)
           shape-errs (keep (fn [[field code msg]]
                              (when (and (contains? graph field) (not (map? (get graph field))))
                                (result/error code msg [field])))
                            graph-map-fields)
           profile-res (policy/validate-profiles (:profiles graph) base-profiles
                                                 {:max-ignore-span-chars max-ignore-span-chars})
           profile-errs (if (result/err? profile-res) (:errors profile-res) [])
           work-errs (validate-works works)
           source-errs (validate-sources works sources all-profiles max-ignore-span-chars)
           top-witness-errs (validate-top-witnesses works sources top-witnesses)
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
                            (dag/find-cycles (update-vals nodes node-trace-targets)))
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

(defn- effective-disposition
  [node]
  (or (:disposition node) :included))

(defn- empty-cluster
  [base]
  (merge base
         {:count 0
          :item_refs #{}
          :included_ids #{}
          :omitted_ids #{}
          :rejected_ids #{}
          :superseded_ids #{}
          :rejected_alternative_count 0
          :dispositions {}
          :witness_ids #{}
          :source_ids #{}}))

(defn- record-cluster-hit
  [clusters id base {:keys [item-ref node-id disposition source-id witness-id rejected-alt?]}]
  (let [prev (get clusters id (empty-cluster base))
        disp-id-key (get disposition-id-fields disposition)
        updated (-> prev
                    (update :count inc)
                    (update :item_refs conj item-ref)
                    (cond-> (and (not rejected-alt?) disp-id-key)
                      (update disp-id-key conj node-id))
                    (cond-> rejected-alt?
                      (-> (update :rejected_alternative_count inc)
                          (update :rejected_ids conj item-ref)))
                    (update :dispositions update disposition (fnil inc 0))
                    (cond-> (some? witness-id) (update :witness_ids conj witness-id))
                    (cond-> (some? source-id) (update :source_ids conj source-id)))]
    (assoc clusters id updated)))

(defn- finalize-cluster
  [cluster id-key extra-dissoc]
  (let [base (-> cluster
                 (assoc :item_count (count (:item_refs cluster))
                        :included_ids (vec (sort (:included_ids cluster)))
                        :omitted_ids (vec (sort (:omitted_ids cluster)))
                        :rejected_ids (vec (sort (:rejected_ids cluster)))
                        :superseded_ids (vec (sort (:superseded_ids cluster)))
                        :dispositions (into (array-map)
                                            (for [k disposition-keys
                                                  :when (contains? (:dispositions cluster) k)]
                                              [k (get (:dispositions cluster) k)]))
                        :witness_ids (vec (sort (:witness_ids cluster)))
                        :source_ids (vec (sort (:source_ids cluster))))
                 (dissoc :item_refs))]
    (apply dissoc (assoc base id-key (get cluster id-key)) extra-dissoc)))

(defn- witness->sources-map
  [sources]
  (reduce (fn [acc sid]
            (if-let [wid (get-in sources [sid :witness :witness_id])]
              (update acc wid (fnil conj []) sid)
              acc))
          {}
          (sort (keys sources))))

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
   (let [{:keys [works sources witnesses nodes]} (index-graph graph)
         witness->sources (witness->sources-map sources)
         record-work-hit (fn [st wk-id hit]
                           (if (some? wk-id)
                             (update st :works record-cluster-hit
                                     wk-id
                                     (cond-> {:work_id wk-id}
                                       (contains? works wk-id) (assoc :work (get works wk-id)))
                                     hit)
                             st))
         record-source-hit (fn [st sid wid sw hit]
                             (let [src-base (medley/assoc-some {:source_id sid}
                                                               :witness_id wid
                                                               :work_id (:work_id sw)
                                                               :witness sw)]
                               (update st :sources record-cluster-hit sid src-base hit)))
         acc (reduce
              (fn [state node-id]
                (let [node (get nodes node-id)
                      disp (effective-disposition node)
                      cited-wids (into #{}
                                       (keep (fn [c] (get-in sources [(:source_id c) :witness :witness_id])))
                                       (:citations node))
                      after-cits (reduce (fn [st c]
                                           (let [sid (:source_id c)
                                                 w (:witness (get sources sid))
                                                 wid (:witness_id w)
                                                 hit {:item-ref node-id
                                                      :node-id node-id
                                                      :disposition disp
                                                      :source-id sid
                                                      :witness-id wid}]
                                             (-> st
                                                 (record-source-hit sid wid w hit)
                                                 (record-work-hit (:work_id w) hit))))
                                         state
                                         (:citations node))
                      after-node-wids (reduce (fn [st wid]
                                                (if (contains? cited-wids wid)
                                                  st
                                                  (let [w (get witnesses wid)
                                                        st-sources (reduce
                                                                    (fn [st2 sid]
                                                                      (let [sw (:witness (get sources sid))]
                                                                        (record-source-hit st2 sid wid sw
                                                                                           {:item-ref node-id
                                                                                            :node-id node-id
                                                                                            :disposition disp
                                                                                            :source-id sid
                                                                                            :witness-id wid})))
                                                                    st
                                                                    (get witness->sources wid))]
                                                    (record-work-hit st-sources (:work_id w)
                                                                     {:item-ref node-id
                                                                      :node-id node-id
                                                                      :disposition disp
                                                                      :witness-id wid}))))
                                              after-cits
                                              (distinct (:witness_ids node)))
                      after-alts (reduce (fn [st [ai alt]]
                                           (reduce (fn [st2 wid]
                                                     (record-work-hit st2 (:work_id (get witnesses wid))
                                                                      {:item-ref (str node-id "#rejected-alt-" ai)
                                                                       :node-id node-id
                                                                       :disposition :rejected
                                                                       :witness-id wid
                                                                       :rejected-alt? true}))
                                                   st
                                                   (:witness_ids alt)))
                                         after-node-wids
                                         (map-indexed vector (:rejected_alternatives node)))]
                  after-alts))
              {:works {} :sources {}}
              (sort (keys nodes)))
         rank (fn [id-key]
                (fn [a b]
                  (compare [(- (:count a)) (- (:item_count a)) (get a id-key)]
                           [(- (:count b)) (- (:item_count b)) (get b id-key)])))
         work-list (->> (:works acc)
                        vals
                        (map #(finalize-cluster % :work_id []))
                        (sort (rank :work_id))
                        vec)
         source-list (->> (:sources acc)
                          vals
                          (map (fn [c]
                                 (let [final (finalize-cluster c :source_id [:source_ids])]
                                   (dissoc final :witness_ids))))
                          (sort (rank :source_id))
                          vec)]
     (privacy/redact-provenance {:works work-list
                                 :sources source-list}
                                opts))))

(defn first-party-frontier
  "Partitions local nodes into `:original`, `:derived`, and `:untraced` sorted
  node-ID vectors plus `:counts`.

  Explicit node `:origin` takes precedence; otherwise nodes with any
  `:citations`, `:traces_to`, or `:witness_ids` classify as `:derived` and
  nodes without provenance links classify as `:untraced`."
  ([graph]
   (first-party-frontier graph {}))
  ([graph opts]
   (let [{:keys [nodes]} (index-graph graph)
         grouped (reduce (fn [acc node-id]
                           (let [node (get nodes node-id)
                                 origin (cond
                                          (contains? #{:original :derived :untraced} (:origin node))
                                          (:origin node)

                                          (or (seq (:citations node))
                                              (seq (:traces_to node))
                                              (seq (:witness_ids node)))
                                          :derived

                                          :else :untraced)]
                             (update acc origin conj node-id)))
                         {:original [] :derived [] :untraced []}
                         (sort (keys nodes)))]
     (privacy/redact-provenance
      (assoc grouped :counts {:original (count (:original grouped))
                              :derived (count (:derived grouped))
                              :untraced (count (:untraced grouped))})
      opts))))

(defn- lock-matches?
  [lock affected-sets target-paths affected-lock-ids lock-id]
  (or (contains? affected-lock-ids lock-id)
      (some (fn [[field set-key]]
              (let [vals-in-lock (get lock field)]
                (and (sequential? vals-in-lock)
                     (boolean (some (get affected-sets set-key) vals-in-lock)))))
            lock-ref-specs)
      (boolean (some #(contains? (:sources affected-sets) (:source_id %))
                     (:citations lock)))
      (and (seq target-paths)
           (boolean (some target-paths (remove nil? (concat (:paths lock) (:input_paths lock))))))))

(defn- redacted-path-placeholder
  [opts]
  (or (:redacted-path-placeholder opts)
      (:redacted_path_placeholder (defaults/section :privacy))))

(defn- propagate-sources-and-witnesses
  [sources initial-sources initial-witnesses]
  (let [witness->sources (witness->sources-map sources)]
    (loop [s-set initial-sources
           w-set initial-witnesses]
      (let [w-next (into w-set
                         (keep (fn [sid] (get-in sources [sid :witness :witness_id])))
                         s-set)
            s-next (into s-set
                         (mapcat #(get witness->sources %))
                         w-next)]
        (if (and (= s-set s-next) (= w-set w-next))
          {:affected-sources s-set :affected-witnesses w-set}
          (recur s-next w-next))))))

(defn blast-radius
  "Computes the reverse transitive impact from any changed upstream `target-id`
  (work ID, source ID, witness ID, source file path, or node ID) to all
  affected works, sources, witnesses, composition nodes, dispositions, rejected
  alternatives, and synthesis locks.

  Redacts private `local_file` path targets unless `:show-private true`."
  ([graph target-id]
   (blast-radius graph target-id {}))
  ([graph target-id opts]
   (let [{:keys [works sources witnesses nodes locks]} (index-graph graph)
         show-private? (true? (:show-private opts))
         has-target? (some? target-id)
         affected-works (if (and has-target? (contains? works target-id)) #{target-id} #{})
         matched-citations (if has-target?
                             (vec (for [node (vals nodes)
                                        c (:citations node)
                                        :when (= (:path c) target-id)]
                                    c))
                             [])
         cit-path-matched? (boolean (seq matched-citations))
         cit-matched-sources (into #{} (keep :source_id) matched-citations)
         initial-witnesses (into #{}
                                 (keep (fn [[wid w]]
                                         (when (and has-target?
                                                    (or (= wid target-id)
                                                        (contains? affected-works (:work_id w))
                                                        (= (:path w) target-id)))
                                           wid)))
                                 witnesses)
         initial-sources (into cit-matched-sources
                               (keep (fn [[sid entry]]
                                       (let [w (:witness entry)]
                                         (when (and has-target?
                                                    (or (= sid target-id)
                                                        (= (:path entry) target-id)
                                                        (= (:path w) target-id)
                                                        (contains? initial-witnesses (:witness_id w))))
                                           sid))))
                               sources)
         {:keys [affected-sources affected-witnesses]}
         (propagate-sources-and-witnesses sources initial-sources initial-witnesses)
         private-path-target? (boolean
                               (and has-target?
                                    (or (some (fn [wid]
                                                (let [w (get witnesses wid)]
                                                  (and (= (:path w) target-id)
                                                       (privacy/private-witness? w))))
                                              affected-witnesses)
                                        (some (fn [sid]
                                                (let [entry (get sources sid)]
                                                  (and (= (:path entry) target-id)
                                                       (privacy/private-witness? (:witness entry)))))
                                              affected-sources)
                                        (some (fn [c]
                                                (privacy/private-witness?
                                                 (get-in sources [(:source_id c) :witness])))
                                              matched-citations))))
         source-paths (keep (fn [sid]
                              (let [entry (get sources sid)]
                                (or (:path entry) (get-in entry [:witness :path]))))
                            affected-sources)
         citation-paths (for [node (vals nodes)
                              c (:citations node)
                              :when (and (some? (:path c))
                                         (or (contains? affected-sources (:source_id c))
                                             (and has-target? (= (:path c) target-id))))]
                          (:path c))
         target-paths (into (if has-target? #{target-id} #{})
                            (concat source-paths citation-paths))
         base-affected-ids (set/union affected-works affected-witnesses affected-sources)
         affected-alts (vec
                        (sort-by (juxt :node_id :index)
                                 (for [nid (sort (keys nodes))
                                       [ai alt] (map-indexed vector (:rejected_alternatives (get nodes nid)))
                                       :when (some affected-witnesses (:witness_ids alt))]
                                   {:node_id nid
                                    :index ai
                                    :option (:option alt)})))
         direct-nodes (into (if (and has-target? (contains? nodes target-id)) #{target-id} #{})
                            (keep (fn [[nid node]]
                                    (when (or (some (fn [c]
                                                      (or (contains? affected-sources (:source_id c))
                                                          (and has-target? (= (:path c) target-id))))
                                                    (:citations node))
                                              (some affected-witnesses (:witness_ids node))
                                              (some base-affected-ids (node-trace-targets node))
                                              (some (fn [alt]
                                                      (some affected-witnesses (:witness_ids alt)))
                                                    (:rejected_alternatives node)))
                                      nid)))
                            nodes)
         reverse-adj (reduce (fn [acc nid]
                               (reduce (fn [m dep]
                                         (update m dep (fnil conj #{}) nid))
                                       acc
                                       (node-trace-targets (get nodes nid))))
                             {}
                             (sort (keys nodes)))
         affected-nodes (loop [frontier (vec (sort direct-nodes))
                               visited direct-nodes]
                          (if-let [curr (first frontier)]
                            (let [dependents (remove visited (get reverse-adj curr))]
                              (recur (into (subvec frontier 1) (sort dependents))
                                     (into visited dependents)))
                            visited))
         affected-lock-ids (into #{}
                                 (keep (fn [nid]
                                         (let [node (get nodes nid)]
                                           (or (:synth_lock_id node) (:lock_id node)))))
                                 affected-nodes)
         affected-sets {:works affected-works
                        :sources affected-sources
                        :witnesses affected-witnesses
                        :nodes affected-nodes
                        :all (set/union base-affected-ids affected-nodes)}
         affected-locks (into #{}
                              (keep (fn [[lid lock]]
                                      (when (and (map? lock)
                                                 (lock-matches? lock affected-sets target-paths affected-lock-ids lid))
                                        lid)))
                              locks)
         target-kind (cond
                       (and has-target? (contains? works target-id)) :work
                       (and has-target? (contains? sources target-id)) :source
                       (and has-target? (contains? witnesses target-id)) :witness
                       (and has-target? (contains? nodes target-id)) :node
                       (or cit-path-matched? (seq affected-sources) (seq affected-witnesses)) :path
                       :else :unknown)
         dispositions (mapv (fn [nid]
                              {:node_id nid
                               :disposition (:disposition (get nodes nid))})
                            (sort affected-nodes))]
     (privacy/redact-provenance
      {:target (if (and private-path-target? (not show-private?))
                 (redacted-path-placeholder opts)
                 target-id)
       :target_kind target-kind
       :works (vec (sort affected-works))
       :sources (vec (sort affected-sources))
       :witnesses (vec (sort affected-witnesses))
       :nodes (vec (sort affected-nodes))
       :dispositions dispositions
       :rejected_alternatives affected-alts
       :synthesis_locks (vec (sort affected-locks))}
      opts))))

(defn claim-source-pairs
  "Emits deterministic structured claim-versus-pinned-source review pairs under
  `{:pairs [...]}` ordered by `[node_id citation_index]`.

  Each pair attaches its resolved `:witness` visibility metadata and passes
  through `citena.privacy/redact-provenance` unless `:show-private true`."
  ([graph]
   (claim-source-pairs graph {}))
  ([graph opts]
   (let [{:keys [works sources nodes]} (index-graph graph)
         pairs (into []
                     (mapcat (fn [node-id]
                               (let [node (get nodes node-id)
                                     claim (or (:claim node) (:text node) (:title node))]
                                 (map-indexed
                                  (fn [idx citation]
                                    (let [entry (get sources (:source_id citation))
                                          witness (:witness entry)
                                          work (when-let [wid (:work_id witness)]
                                                 (get works wid))
                                          resolved (if entry
                                                     (overlay-citation entry witness work citation)
                                                     citation)]
                                      (medley/assoc-some {:node_id node-id
                                                          :citation_index idx
                                                          :source_id (:source_id citation)
                                                          :mode (:mode citation)}
                                                         :claim claim
                                                         :disposition (:disposition node)
                                                         :origin (:origin node)
                                                         :verification_status (or (:verification_status citation)
                                                                                  (:verification_status node))
                                                         :work_id (:work_id witness)
                                                         :work work
                                                         :witness witness
                                                         :path (:path resolved)
                                                         :container (:container resolved)
                                                         :span (:span resolved)
                                                         :hashes (:hashes resolved)
                                                         :notes (:notes citation))))
                                  (:citations node)))))
                     (sort (keys nodes)))]
     (privacy/redact-provenance {:pairs pairs} opts))))

(defn unused-witnesses
  "Returns a deterministic sorted vector of `{:source_id :witness_id :kind :witness}`
  entries for `sources.yaml` entries unreferenced by any node `:citations`,
  `:source_id`, `:witness_id`, `:traces_to`, `:witness_ids`,
  `:rejected_alternatives`, observation ledgers, or synthesis locks, redacted
  through `citena.privacy/redact-provenance` unless `:show-private true`.

  Options:
  - `:ledgers` — sequence of observation ledger maps whose `:entries` `:witness_ids` count as live references.
  - `:extra-citations` — sequence of document-level citation maps whose `:source_id` values count as live references.
  - `:extra-source-ids` — sequence of additional referenced source IDs.
  - `:extra-witness-ids` — sequence of additional referenced witness IDs.
  - `:show-private` — disable private witness redaction when true."
  ([graph]
   (unused-witnesses graph {}))
  ([graph opts]
   (let [{:keys [sources nodes locks]} (index-graph graph)
         all-ledgers (concat (when (sequential? (:ledgers graph)) (:ledgers graph))
                             (when (sequential? (:ledgers opts)) (:ledgers opts)))
         referenced-sources
         (into #{}
               (concat (for [node (vals nodes)
                             c (:citations node)
                             :let [sid (:source_id c)]
                             :when (some? sid)]
                         sid)
                       (keep :source_id (vals nodes))
                       (keep :source_id (:extra-citations opts))
                       (remove nil? (:extra-source-ids opts))
                       (for [node (vals nodes)
                             t (node-trace-targets node)]
                         t)
                       (for [lock (vals locks)
                             :when (map? lock)
                             sid (concat (:source_ids lock)
                                         (:sources lock)
                                         (:traces_to lock)
                                         (keep :source_id (:citations lock)))
                             :when (some? sid)]
                         sid)))
         referenced-sources
         (into referenced-sources
               (keep (fn [sid]
                       (get-in sources [sid :witness :code_ref :source_id])))
               referenced-sources)
         referenced-witnesses
         (into #{}
               (concat (for [node (vals nodes)
                             wid (concat (:witness_ids node)
                                         (when-let [w (:witness_id node)] [w])
                                         (node-trace-targets node)
                                         (mapcat :witness_ids (:rejected_alternatives node)))
                             :when (some? wid)]
                         wid)
                       (for [ledger all-ledgers
                             :when (map? ledger)
                             entry (:entries ledger)
                             wid (:witness_ids entry)
                             :when (some? wid)]
                         wid)
                       (remove nil? (:extra-witness-ids opts))
                       (for [lock (vals locks)
                             :when (map? lock)
                             wid (concat (:witness_ids lock)
                                         (:witnesses lock)
                                         (:traces_to lock))
                             :when (some? wid)]
                         wid)))
         unused (into []
                      (keep (fn [sid]
                              (let [entry (get sources sid)
                                    w (:witness entry)
                                    wid (:witness_id w)]
                                (when-not (or (contains? referenced-sources sid)
                                              (and (some? wid)
                                                   (contains? referenced-witnesses wid)))
                                  (medley/assoc-some {:source_id sid}
                                                     :witness_id wid
                                                     :kind (:kind w)
                                                     :witness w)))))
                      (sort (keys sources)))]
     (privacy/redact-provenance unused opts))))

(defn- non-public-witness-reason
  [witness]
  (when (map? witness)
    (let [vis (:visibility witness)]
      (cond
        (= :local_file (:kind witness))
        "local_file witness is forbidden under --public-only"

        (true? (:private witness))
        "witness marked private: true is forbidden under --public-only"

        (true? (:copyrighted witness))
        "witness marked copyrighted: true is forbidden under --public-only"

        (and (some? vis)
             (not= :public vis))
        (str "witness visibility "
             (if (keyword? vis) (name vis) (str vis))
             " is forbidden under --public-only")

        :else nil))))

(defn check-public-only
  "Validates that every witness in `graph` (`:sources` and top-level `:witnesses`)
  is public (rejecting `local_file`, `private: true`, `copyrighted: true`, and
  non-`public` `:visibility`), returning a `citena.result` envelope."
  [graph]
  (let [{:keys [sources top-witnesses]} (index-graph graph)
        source-wids (into #{}
                          (keep #(get-in % [:witness :witness_id]))
                          (vals sources))
        src-errs (into []
                       (keep (fn [sid]
                               (let [w (get-in sources [sid :witness])]
                                 (when-let [reason (non-public-witness-reason w)]
                                   (result/error :policy/non-public-witness
                                                 (str "Source " sid
                                                      (when-let [wid (:witness_id w)] (str " (witness " wid ")"))
                                                      ": " reason)
                                                 [:sources sid :witness])))))
                       (sort (keys sources)))
        top-errs (into []
                       (keep (fn [wid]
                               (when-not (contains? source-wids wid)
                                 (let [w (get top-witnesses wid)]
                                   (when-let [reason (non-public-witness-reason w)]
                                     (result/error :policy/non-public-witness
                                                   (str "Witness " wid ": " reason)
                                                   [:witnesses wid]))))))
                       (sort (keys top-witnesses)))
        all-errs (into src-errs top-errs)]
    (if (seq all-errs)
      (result/errors all-errs)
      (result/ok graph))))
