(ns citena.graph.query
  "Internal deterministic provenance query engine backing `citena.graph`.

  All query outputs attach resolved witness visibility metadata and pass
  through `citena.privacy/redact-provenance` unless `:show-private true`."
  (:require
   [citena.defaults :as defaults]
   [citena.privacy :as privacy]
   [clojure.set :as set]
   [medley.core :as medley]))

(def ^:private disposition-keys
  [:included :omitted :rejected :superseded])

(def ^:private disposition-id-fields
  {:included :included_ids
   :omitted :omitted_ids
   :rejected :rejected_ids
   :superseded :superseded_ids})

(def ^:private lock-ref-specs
  [[:node_ids :nodes]
   [:source_ids :sources]
   [:witness_ids :witnesses]
   [:work_ids :works]
   [:traces_to :all]])

(defn- non-empty-string?
  [x]
  (and (string? x) (pos? (count x))))

(defn node-trace-targets
  "Returns the deduplicated vector of non-empty string trace targets declared
  directly on `node` or on any of its `:citations`."
  [node]
  (let [direct (when (vector? (:traces_to node))
                 (filter non-empty-string? (:traces_to node)))
        from-citations (when (vector? (:citations node))
                         (mapcat (fn [c]
                                   (when (and (map? c) (vector? (:traces_to c)))
                                     (filter non-empty-string? (:traces_to c))))
                                 (:citations node)))]
    (vec (distinct (concat direct from-citations)))))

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
  node-level `:witness_ids`)."
  [indexed-graph opts]
  (let [{:keys [works sources witnesses nodes]} indexed-graph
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
                               opts)))

(defn first-party-frontier
  "Partitions local nodes into `:original`, `:derived`, and `:untraced` sorted
  node-ID vectors plus `:counts`."
  [indexed-graph opts]
  (let [{:keys [nodes]} indexed-graph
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
     opts)))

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
  to all affected works, sources, witnesses, composition nodes, dispositions,
  rejected alternatives, and synthesis locks."
  [indexed-graph target-id opts]
  (let [{:keys [works sources witnesses nodes locks]} indexed-graph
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
     opts)))

(defn claim-source-pairs
  "Emits deterministic structured claim-versus-pinned-source review pairs under
  `{:pairs [...]}` ordered by `[node_id citation_index]`."
  [indexed-graph overlay-citation-fn opts]
  (let [{:keys [works sources nodes]} indexed-graph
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
                                                    (overlay-citation-fn entry witness work citation)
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
    (privacy/redact-provenance {:pairs pairs} opts)))

(defn unused-witnesses
  "Returns a deterministic sorted vector of `{:source_id :witness_id :kind :witness}`
  entries for `sources.yaml` entries unreferenced by any node `:citations`,
  `:source_id`, `:witness_id`, `:traces_to`, `:witness_ids`,
  `:rejected_alternatives`, observation ledgers, or synthesis locks."
  [indexed-graph opts]
  (let [{:keys [sources nodes locks ledgers]} indexed-graph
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
    (privacy/redact-provenance unused opts)))
