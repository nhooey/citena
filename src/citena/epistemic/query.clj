(ns citena.epistemic.query
  "Pure deterministic epistemic graph query engine implementing `#print axioms`-style
  transitive ground-witness flattening (`ground-closure`), ordered derivation
  `reasoning_breadcrumbs`, `cited | original | uncited` origin classification,
  author clustering, blast radius, claim-source review pairs, and unused
  witness detection.

  Depends strictly on foundation and kernel namespaces with zero imports from
  composition, view-model, CLI, or emitter layers. All query outputs attach
  resolved witness visibility metadata and pass through
  `citena.privacy/redact-provenance` unless `:show-private true`."
  (:require
   [citena.defaults :as defaults]
   [citena.kernel.overlay :as overlay]
   [citena.policy :as policy]
   [citena.privacy :as privacy]
   [citena.result :as result]
   [clojure.set :as set]
   [medley.core :as medley]))

(def ^:private disposition-keys
  [:included :omitted :rejected :superseded])

(def ^:private disposition-id-fields
  {:included :included_ids
   :omitted :omitted_ids
   :rejected :rejected_ids
   :superseded :superseded_ids})

(defn- non-empty-string?
  [x]
  (and (string? x) (pos? (count x))))

(defn collect-witnesses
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
                                     w (overlay/normalize-source-witness source-id (:witness entry))]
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

(defn index-graph
  "Indexes a provenance graph map into a normalized internal representation
  with resolved witness maps and combined volatility profiles."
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
    {::indexed? true
     :works works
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

(defn ensure-indexed
  "Returns `graph` unchanged when already indexed by `index-graph`, otherwise
  indexes it."
  [graph]
  (if (and (map? graph) (true? (::indexed? graph)))
    graph
    (index-graph (if (map? graph) graph {}))))

(defn trace-entry->target-id
  "Extracts the non-empty string target ID from a concise string `traces_to`
  entry or a typed epistemic edge map `{:to ...}`, or returns nil."
  [entry]
  (cond
    (non-empty-string? entry) entry
    (and (map? entry) (non-empty-string? (:to entry))) (:to entry)
    :else nil))

(defn normalize-trace-edge
  "Normalizes a concise string target ID or typed epistemic edge map
  `{:to :relation? :warrant?}` from `from-id` into a closed
  `:citena/EpistemicEdge` map, or returns nil if malformed."
  [from-id entry]
  (cond
    (non-empty-string? entry)
    {:from from-id :to entry}

    (and (map? entry) (non-empty-string? (:to entry)))
    (medley/assoc-some {:from from-id :to (:to entry)}
                       :relation (:relation entry)
                       :warrant (:warrant entry))

    :else nil))

(defn node-trace-edges
  "Returns the deduplicated vector of canonical `:citena/EpistemicEdge` maps
  declared directly on `node` or on any of its `:citations`."
  [node-id node]
  (let [direct (when (vector? (:traces_to node))
                 (keep #(normalize-trace-edge node-id %) (:traces_to node)))
        from-citations (when (vector? (:citations node))
                         (mapcat (fn [c]
                                   (when (and (map? c) (vector? (:traces_to c)))
                                     (keep #(normalize-trace-edge node-id %) (:traces_to c))))
                                 (:citations node)))]
    (vec (distinct (concat direct from-citations)))))

(defn node-trace-targets
  "Returns the deduplicated vector of non-empty string trace targets declared
  directly on `node` or on any of its `:citations` (accepting both concise
  string target IDs and typed epistemic edge maps)."
  [node]
  (let [direct (when (vector? (:traces_to node))
                 (keep trace-entry->target-id (:traces_to node)))
        from-citations (when (vector? (:citations node))
                         (mapcat (fn [c]
                                   (when (and (map? c) (vector? (:traces_to c)))
                                     (keep trace-entry->target-id (:traces_to c))))
                                 (:citations node)))]
    (vec (distinct (concat direct from-citations)))))

(defn- effective-disposition
  [node]
  (or (:disposition node) :included))

(defn- witness->sources-map
  [sources]
  (reduce (fn [acc sid]
            (let [w (overlay/normalize-source-witness sid (get-in sources [sid :witness]))]
              (if-let [wid (:witness_id w)]
                (update acc wid (fnil conj []) sid)
                acc)))
          {}
          (sort (keys sources))))

;; ---------------------------------------------------------------------------
;; Transitive ground-witness closure (`#print axioms`-style) & breadcrumbs
;; ---------------------------------------------------------------------------

(defn- record-source-ground
  [acc sources sid]
  (if-let [entry (get sources sid)]
    (let [w (overlay/normalize-source-witness sid (:witness entry))
          wid (:witness_id w)
          wk-id (:work_id w)]
      (cond-> (update acc :source-ids conj sid)
        (some? wid) (-> (update :witness-ids conj wid)
                        (update-in [:witness->cited-sources wid] (fnil conj #{}) sid))
        (some? wk-id) (update :work-ids conj wk-id)))
    acc))

(defn- record-witness-ground
  [acc witnesses witness->sources wid]
  (if-let [w (get witnesses wid)]
    (let [wk-id (:work_id w)
          backing-sids (get witness->sources wid)]
      (cond-> (update acc :witness-ids conj wid)
        (seq backing-sids) (update :source-ids into backing-sids)
        (some? wk-id) (update :work-ids conj wk-id)))
    acc))

(defn- record-node-direct-ground
  [acc sources witnesses witness->sources node]
  (let [after-cits (reduce (fn [st c]
                             (if-let [sid (when (map? c) (:source_id c))]
                               (record-source-ground st sources sid)
                               st))
                           acc
                           (:citations node))
        after-src (if-let [sid (:source_id node)]
                    (record-source-ground after-cits sources sid)
                    after-cits)
        direct-wids (concat (:witness_ids node)
                            (when-let [w (:witness_id node)] [w]))]
    (reduce (fn [st wid]
              (record-witness-ground st witnesses witness->sources wid))
            after-src
            direct-wids)))

(defn- classify-trace-target
  [{:keys [nodes sources witnesses works]} target-id]
  (cond
    (contains? nodes target-id) :node
    (contains? sources target-id) :source
    (contains? witnesses target-id) :witness
    (contains? works target-id) :work
    :else :unknown))

(defn- build-breadcrumb
  [edge depth target-kind target-node]
  (let [reasons (when (and (= :node target-kind) (vector? (:reasons target-node)))
                  (:reasons target-node))
        maintainer-reasons (when (seq reasons)
                             (filterv #(= :maintainer (:audience %)) reasons))
        agent-reasons (when (seq reasons)
                        (filterv #(= :agent (:audience %)) reasons))]
    (medley/assoc-some {:from (:from edge)
                        :to (:to edge)
                        :depth depth
                        :target_kind target-kind}
                       :relation (:relation edge)
                       :warrant (:warrant edge)
                       :reasons (when (seq reasons) reasons)
                       :maintainer_reasons (when (seq maintainer-reasons) maintainer-reasons)
                       :agent_reasons (when (seq agent-reasons) agent-reasons))))

(defn- compute-node-closure-raw
  [{:keys [works sources witnesses nodes] :as indexed} witness->sources root-id]
  (let [root-node (get nodes root-id)
        init-acc {:source-ids #{}
                  :witness-ids #{}
                  :work-ids #{}
                  :witness->cited-sources {}
                  :via-nodes #{}
                  :breadcrumbs []
                  :seen-edges #{}}
        final-acc
        (loop [queue [[root-id 0]]
               expanded #{root-id}
               acc init-acc]
          (if (empty? queue)
            acc
            (let [[curr depth] (first queue)
                  rest-q (subvec queue 1)
                  curr-node (get nodes curr)
                  acc1 (if (map? curr-node)
                         (record-node-direct-ground acc sources witnesses witness->sources curr-node)
                         acc)
                  edges (if (map? curr-node) (node-trace-edges curr curr-node) [])
                  [next-q next-exp next-acc]
                  (reduce
                   (fn [[q exp st] edge]
                     (let [target (:to edge)
                           tkind (classify-trace-target indexed target)
                           edge-key [(:from edge) target (:relation edge) (:warrant edge)]]
                       (if (= :unknown tkind)
                         [q exp st]
                         (let [st-bc (if (contains? (:seen-edges st) edge-key)
                                       st
                                       (-> st
                                           (update :seen-edges conj edge-key)
                                           (update :breadcrumbs conj
                                                   (build-breadcrumb edge (inc depth) tkind (get nodes target)))))]
                           (case tkind
                             :node
                             (let [st-via (if (= target root-id)
                                            st-bc
                                            (update st-bc :via-nodes conj target))]
                               (if (contains? exp target)
                                 [q exp st-via]
                                 [(conj q [target (inc depth)])
                                  (conj exp target)
                                  st-via]))

                             :source
                             [q exp (record-source-ground st-bc sources target)]

                             :witness
                             [q exp (record-witness-ground st-bc witnesses witness->sources target)]

                             :work
                             [q exp (update st-bc :work-ids conj target)])))))
                   [rest-q expanded acc1]
                   edges)]
              (recur next-q next-exp next-acc))))
        ground-source-ids (vec (sort (:source-ids final-acc)))
        ground-witness-ids (vec (sort (:witness-ids final-acc)))
        ground-work-ids (vec (sort (:work-ids final-acc)))
        via-nodes (vec (sort (:via-nodes final-acc)))
        ground-witnesses (mapv (fn [wid]
                                 (let [w (get witnesses wid)
                                       cited-sids (get-in final-acc [:witness->cited-sources wid])
                                       sids (vec (sort (if (seq cited-sids)
                                                         cited-sids
                                                         (get witness->sources wid))))
                                       wk-id (:work_id w)
                                       wk (when wk-id (get works wk-id))]
                                   (medley/assoc-some {:witness_id wid}
                                                      :source_ids (when (seq sids) sids)
                                                      :work_id wk-id
                                                      :witness w
                                                      :work wk)))
                               ground-witness-ids)
        ground-works (mapv (fn [wk-id]
                             (medley/assoc-some {:work_id wk-id}
                                                :work (get works wk-id)))
                           ground-work-ids)
        declared-origin (when (map? root-node) (:origin root-node))
        has-ground? (boolean (or (seq ground-witness-ids)
                                 (seq ground-source-ids)
                                 (seq ground-work-ids)))
        classified-origin (cond
                            (= :original declared-origin) :original
                            has-ground? :cited
                            :else :uncited)]
    (medley/assoc-some
     {:node_id root-id
      :origin classified-origin
      :ground_witness_ids ground-witness-ids
      :ground_source_ids ground-source-ids
      :ground_work_ids ground-work-ids
      :ground_witnesses ground-witnesses
      :ground_works ground-works
      :via_nodes via-nodes
      :reasoning_breadcrumbs (:breadcrumbs final-acc)}
     :declared_origin declared-origin)))

(defn node-ground-closure
  "Computes `#print axioms`-style transitively flattened ground witnesses and
  ordered `reasoning_breadcrumbs` for a single `node-id`, classifying `:origin`
  into `:cited`, `:original`, or `:uncited` and redacting private witnesses
  unless `:show-private true`."
  ([graph node-id]
   (node-ground-closure graph node-id {}))
  ([graph node-id opts]
   (let [indexed (ensure-indexed graph)
         witness->sources (witness->sources-map (:sources indexed))
         raw (compute-node-closure-raw indexed witness->sources node-id)]
     (privacy/redact-provenance raw opts))))

(defn reasoning-breadcrumbs
  "Returns the ordered deterministic `reasoning_breadcrumbs` vector for
  `node-id`, preserving each intermediate derivation hop (`:from`, `:to`,
  `:depth`, `:target_kind`, optional `:relation`, `:warrant`, and target
  `:maintainer`/`:agent` `:reasons`)."
  ([graph node-id]
   (reasoning-breadcrumbs graph node-id {}))
  ([graph node-id opts]
   (:reasoning_breadcrumbs (node-ground-closure graph node-id opts))))

(defn ground-closure
  "Computes `#print axioms`-style transitively flattened ground witnesses,
  ordered `reasoning_breadcrumbs`, and `cited | original | uncited` bucket
  classification for every node in `graph`.

  Returns `{:nodes {node-id closure-map ...} :frontier {:cited [...] :original
  [...] :uncited [...] :counts {:cited N :original N :uncited N}}}` redacted
  via `citena.privacy/redact-provenance` unless `:show-private true`."
  ([graph]
   (ground-closure graph {}))
  ([graph opts]
   (let [indexed (ensure-indexed graph)
         witness->sources (witness->sources-map (:sources indexed))
         node-ids (sort (keys (:nodes indexed)))
         closures (into (sorted-map)
                        (map (fn [nid]
                               [nid (compute-node-closure-raw indexed witness->sources nid)]))
                        node-ids)
         frontier-groups (reduce (fn [acc nid]
                                   (let [origin (:origin (get closures nid))]
                                     (update acc origin conj nid)))
                                 {:cited [] :original [] :uncited []}
                                 node-ids)
         frontier (assoc frontier-groups
                         :counts {:cited (count (:cited frontier-groups))
                                  :original (count (:original frontier-groups))
                                  :uncited (count (:uncited frontier-groups))})]
     (privacy/redact-provenance {:nodes closures
                                 :frontier frontier}
                                opts))))

;; ---------------------------------------------------------------------------
;; Frontier, author clusters, blast radius, claim-source pairs, unused witnesses
;; ---------------------------------------------------------------------------

(defn first-party-frontier
  "Partitions local nodes into `:cited`, `:original`, and `:uncited` sorted
  node-ID vectors plus `:counts` via transitive `ground-closure`.

  Nodes with explicit `origin: :original` classify as `:original` without
  requiring external ground witnesses; nodes lacking explicit `origin:
  :original` classify as `:cited` when resolving to at least one transitive
  ground witness/source/work and `:uncited` otherwise."
  ([graph]
   (first-party-frontier graph {}))
  ([graph opts]
   (:frontier (ground-closure graph opts))))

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

(defn author-clusters
  "Aggregates and ranks recurring canonical works and sources across included,
  omitted, rejected, and superseded items (plus `rejected_alternatives` and
  node-level `:witness_ids`)."
  ([graph]
   (author-clusters graph {}))
  ([graph opts]
   (let [{:keys [works sources witnesses nodes]} (ensure-indexed graph)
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
                                       (keep (fn [c]
                                               (let [sid (:source_id c)]
                                                 (:witness_id (overlay/normalize-source-witness
                                                               sid (get-in sources [sid :witness]))))))
                                       (:citations node))
                      after-cits (reduce (fn [st c]
                                           (let [sid (:source_id c)
                                                 w (overlay/normalize-source-witness sid (:witness (get sources sid)))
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
                                                                      (let [sw (overlay/normalize-source-witness
                                                                                sid (:witness (get sources sid)))]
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
                         (keep (fn [sid]
                                 (:witness_id (overlay/normalize-source-witness
                                               sid (get-in sources [sid :witness])))))
                         s-set)
            s-next (into s-set
                         (mapcat #(get witness->sources %))
                         w-next)]
        (if (and (= s-set s-next) (= w-set w-next))
          {:affected-sources s-set :affected-witnesses w-set}
          (recur s-next w-next))))))

(defn blast-radius
  "Computes the reverse transitive impact from any changed upstream `target-id`
  to all affected works, sources, witnesses, composition nodes, dispositions,
  and rejected alternatives."
  ([graph target-id]
   (blast-radius graph target-id {}))
  ([graph target-id opts]
   (let [{:keys [works sources witnesses nodes]} (ensure-indexed graph)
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
                                       (let [w (overlay/normalize-source-witness sid (:witness entry))]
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
       :rejected_alternatives affected-alts}
      opts))))

(defn claim-source-pairs
  "Emits deterministic structured claim-versus-pinned-source review pairs under
  `{:pairs [...]}` ordered by `[node_id citation_index]`."
  ([graph]
   (claim-source-pairs graph overlay/overlay-citation {}))
  ([graph opts]
   (claim-source-pairs graph overlay/overlay-citation opts))
  ([graph overlay-citation-fn opts]
   (let [{:keys [works sources nodes]} (ensure-indexed graph)
         pairs (into []
                     (mapcat (fn [node-id]
                               (let [node (get nodes node-id)
                                     claim (or (:claim node) (:text node) (:title node))]
                                 (map-indexed
                                  (fn [idx citation]
                                    (let [sid (:source_id citation)
                                          entry (get sources sid)
                                          witness (when entry
                                                    (overlay/normalize-source-witness sid (:witness entry)))
                                          work (when-let [wid (:work_id witness)]
                                                 (get works wid))
                                          resolved (if entry
                                                     (overlay-citation-fn entry witness work citation)
                                                     citation)]
                                      (medley/assoc-some {:node_id node-id
                                                          :citation_index idx
                                                          :source_id sid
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
  `:rejected_alternatives`, or observation ledgers."
  ([graph]
   (unused-witnesses graph {}))
  ([graph opts]
   (let [{:keys [sources nodes ledgers]} (ensure-indexed graph)
         all-ledgers (concat (when (sequential? ledgers) ledgers)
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
                         t)))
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
                       (remove nil? (:extra-witness-ids opts))))
         unused (into []
                      (keep (fn [sid]
                              (let [entry (get sources sid)
                                    w (overlay/normalize-source-witness sid (:witness entry))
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
