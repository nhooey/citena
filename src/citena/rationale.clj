(ns citena.rationale
  "Pure disposition classification and dual-audience reason partitioning.

  Evaluates first-class node dispositions (`:included`, `:omitted`, `:rejected`,
  `:superseded`) composed with an optional caller-supplied `:node-classifier`,
  and strictly isolates `:maintainer` reasons, non-included dispositions, and
  `rejected_alternatives` from primary emitted views."
  (:require
   [citena.privacy :as privacy]
   [citena.result :as result]
   [citena.schema :as schema]))

(def ^:private disposition-keys
  [:included :omitted :rejected :superseded])

(def ^:private classifier-dispositions
  #{:included :omitted})

(def ^:private primary-stripped-node-keys
  [:reasons :rejected_alternatives :maintainer_reasons :classifier_reason])

(defn split-reasons
  "Validates `reasons` (treating `nil` as `[]`) against `:citena/Reasons` and
  splits entries strictly into `{:maintainer [...] :agent [...]}`."
  [reasons]
  (let [normalized (if (nil? reasons) [] reasons)
        res (schema/validate :citena/Reasons normalized)]
    (if (result/err? res)
      res
      (result/ok
       (reduce (fn [acc reason]
                 (update acc (:audience reason) conj reason))
               {:maintainer [] :agent []}
               normalized)))))

(defn- validate-classifier-output
  [output path]
  (cond
    (nil? output)
    (result/ok nil)

    (not (map? output))
    (result/err :rationale/invalid-classifier-result
                "node-classifier must return nil or a map with :disposition"
                path)

    (not (contains? classifier-dispositions (:disposition output)))
    (result/err :rationale/invalid-classifier-disposition
                "node-classifier :disposition must be :included or :omitted"
                (conj path :disposition))

    (some? (:reason output))
    (let [reason (:reason output)
          r-res (schema/validate :citena/Reason reason)]
      (cond
        (result/err? r-res)
        (result/map-error-path r-res (conj path :reason))

        (not= :maintainer (:audience reason))
        (result/err :rationale/invalid-classifier-reason
                    "node-classifier :reason must use :audience :maintainer"
                    (conj path :reason :audience))

        :else
        (result/ok (select-keys output [:disposition :reason]))))

    :else
    (result/ok (select-keys output [:disposition :reason]))))

(defn- split-rejected-alternatives
  [node-id alts path]
  (cond
    (nil? alts)
    (result/ok [])

    (not (vector? alts))
    (result/err :rationale/invalid-rejected-alternatives
                "rejected_alternatives must be a vector"
                path)

    :else
    (result/collect
     (map-indexed
      (fn [idx alt]
        (let [alt-path (conj path idx)
              v-res (schema/validate :citena/RejectedAlternative alt)]
          (if (result/err? v-res)
            (result/map-error-path v-res alt-path)
            (let [split (:value (split-reasons (:reasons alt)))]
              (result/ok (cond-> {:node_id node-id
                                  :index idx
                                  :option (:option alt)
                                  :reasons (:reasons alt)
                                  :maintainer_reasons (:maintainer split)
                                  :agent_reasons (:agent split)}
                           (contains? alt :witness_ids)
                           (assoc :witness_ids (:witness_ids alt))))))))
      alts))))

(defn- sanitize-citation
  [citation include-agent-reasons?]
  (let [base (dissoc citation :reasons :rejected_alternatives :maintainer_reasons :classifier_reason)]
    (if (and include-agent-reasons? (vector? (:reasons citation)))
      (let [agent-only (filterv #(= :agent (:audience %)) (:reasons citation))]
        (if (seq agent-only)
          (assoc base :reasons agent-only)
          base))
      base)))

(defn- citation-included?
  [citation]
  (or (not (map? citation))
      (not (contains? citation :disposition))
      (= :included (:disposition citation))))

(defn sanitize-node
  "Strips maintainer rationale, non-included citations, `rejected_alternatives`,
  and `classifier_reason` from `node` before primary emission or extension
  rendering.

  Options:
  - `:include-agent-reasons?` — preserve `:agent` citation reasons and attach
    `:agent_reasons` when non-empty (default `false`).
  - `:agent-reasons` — pre-split `:agent` reasons vector for `:agent_reasons`.
  - `:keep-node-agent-reasons?` — retain `:agent`-only entries under `:reasons`
    on `node` (used by `:leaf-handlers` renderers, default `false`).
  - `:force-included-disposition?` — set `:disposition :included` (default `true`)."
  [node {:keys [include-agent-reasons? agent-reasons keep-node-agent-reasons? force-included-disposition?]
         :or {include-agent-reasons? false
              keep-node-agent-reasons? false
              force-included-disposition? true}}]
  (let [agent-only (when (and keep-node-agent-reasons? (vector? (:reasons node)))
                     (filterv #(= :agent (:audience %)) (:reasons node)))
        stripped (apply dissoc node primary-stripped-node-keys)
        with-cits (if (vector? (:citations stripped))
                    (update stripped :citations
                            (fn [cits]
                              (into []
                                    (comp (filter citation-included?)
                                          (map (fn [c]
                                                 (if (map? c)
                                                   (sanitize-citation c include-agent-reasons?)
                                                   c))))
                                    cits)))
                    stripped)]
    (cond-> with-cits
      force-included-disposition? (assoc :disposition :included)
      (seq agent-only) (assoc :reasons agent-only)
      (and include-agent-reasons? (seq agent-reasons))
      (assoc :agent_reasons agent-reasons))))

(defn- classify-citations
  [node-id citations]
  (if-not (vector? citations)
    {:errors [] :citation_reasons [] :non_included_citations []}
    (reduce (fn [acc [ci c]]
              (if-not (map? c)
                acc
                (let [c-path [:citations ci]
                      has-disp? (contains? c :disposition)
                      c-disp (if has-disp? (:disposition c) :included)
                      disp-res (if has-disp?
                                 (schema/validate :citena/Disposition c-disp)
                                 (result/ok :included))
                      has-reasons? (contains? c :reasons)
                      r-res (if has-reasons?
                              (split-reasons (:reasons c))
                              (result/ok {:maintainer [] :agent []}))
                      c-errs (concat (result/errors-at disp-res (conj c-path :disposition))
                                     (result/errors-at r-res (conj c-path :reasons)))]
                  (if (seq c-errs)
                    (update acc :errors into c-errs)
                    (let [{:keys [maintainer agent]} (:value r-res)
                          entry (cond-> {:node_id node-id
                                         :citation_index ci
                                         :disposition c-disp
                                         :maintainer_reasons maintainer
                                         :agent_reasons agent}
                                  (some? (:source_id c)) (assoc :source_id (:source_id c)))]
                      (cond-> acc
                        (or (seq maintainer) (seq agent))
                        (update :citation_reasons conj entry)

                        (not= :included c-disp)
                        (update :non_included_citations conj entry)))))))
            {:errors [] :citation_reasons [] :non_included_citations []}
            (map-indexed vector citations))))

(defn classify-node
  "Classifies a single node map using its declared `:disposition` (defaulting
  to `:included`) composed with an optional `:node-classifier` function
  `(fn [node ctx] nil | {:disposition :included|:omitted :reason {:audience :maintainer :text str}})`.

  Declared non-included dispositions (`:omitted`, `:rejected`, `:superseded`)
  are preserved intact and never resurrected by `:node-classifier`.

  Returns a `citena.result` envelope with split `:maintainer_reasons`,
  `:agent_reasons`, `:inline_agent_reasons`, and `:rejected_alternatives`."
  ([node]
   (classify-node node {}))
  ([node {:keys [node-classifier ctx include-agent-reasons?]
          :or {ctx {} include-agent-reasons? false}}]
   (if-not (map? node)
     (result/err :rationale/invalid-node "Node must be a map")
     (let [node-id (:id node)
           declared (if (contains? node :disposition) (:disposition node) :included)
           disp-res (schema/validate :citena/Disposition declared)
           reasons-res (split-reasons (:reasons node))
           alts-res (split-rejected-alternatives node-id
                                                 (:rejected_alternatives node)
                                                 [:rejected_alternatives])
           cit-outcome (classify-citations node-id (:citations node))
           classifier-res (cond
                            (result/err? disp-res) (result/ok nil)
                            (nil? node-classifier) (result/ok nil)
                            (not= :included declared) (result/ok nil)
                            (not (ifn? node-classifier))
                            (result/err :rationale/invalid-classifier
                                        "node-classifier must be callable"
                                        [:node-classifier])
                            :else
                            (validate-classifier-output (node-classifier node ctx)
                                                        [:node-classifier]))
           errs (vec (concat (result/errors-at disp-res [:disposition])
                             (result/errors-at reasons-res [:reasons])
                             (result/errors-at alts-res [])
                             (:errors cit-outcome)
                             (result/errors-at classifier-res [])))]
       (if (seq errs)
         (result/errors errs)
         (let [cls (:value classifier-res)
               effective (if (and (= :included declared) (some? (:disposition cls)))
                           (:disposition cls)
                           declared)
               cls-reason (:reason cls)
               {:keys [maintainer agent]} (:value reasons-res)
               maintainer-all (cond-> maintainer
                                (some? cls-reason) (conj cls-reason))
               included? (= :included effective)
               inline-agent (if (and included? (true? include-agent-reasons?))
                              agent
                              [])]
           (result/ok
            {:id node-id
             :node node
             :declared_disposition declared
             :disposition effective
             :included? included?
             :classifier_reason cls-reason
             :maintainer_reasons maintainer-all
             :agent_reasons agent
             :inline_agent_reasons inline-agent
             :citation_reasons (:citation_reasons cit-outcome)
             :non_included_citations (:non_included_citations cit-outcome)
             :rejected_alternatives (:value alts-res)})))))))

(defn- normalize-nodes
  [nodes]
  (cond
    (map? nodes)
    (result/ok
     (mapv (fn [node-id]
             (let [node (get nodes node-id)]
               (if (and (map? node) (nil? (:id node)))
                 (assoc node :id node-id)
                 node)))
           (sort (keys nodes))))

    (sequential? nodes)
    (result/ok (vec nodes))

    :else
    (result/err :rationale/invalid-nodes
                "nodes must be a sequential collection or map")))

(defn- rationale-entry
  [classified]
  (cond-> {:id (:id classified)
           :declared_disposition (:declared_disposition classified)
           :disposition (:disposition classified)
           :maintainer_reasons (:maintainer_reasons classified)
           :agent_reasons (:agent_reasons classified)
           :citation_reasons (:citation_reasons classified)
           :non_included_citations (:non_included_citations classified)
           :rejected_alternatives (:rejected_alternatives classified)}
    (some? (:classifier_reason classified))
    (assoc :classifier_reason (:classifier_reason classified))))

(defn has-maintainer-rationale?
  "Returns true when classified node record `classified` carries node-level or
  citation-level `:maintainer` reasons."
  [classified]
  (boolean (or (seq (:maintainer_reasons classified))
               (some #(seq (:maintainer_reasons %)) (:citation_reasons classified)))))

(defn disposition-counts
  "Returns an insertion-ordered `array-map` counting records across
  `:included`, `:omitted`, `:rejected`, and `:superseded`."
  [records]
  (let [freqs (frequencies (map :disposition records))]
    (into (array-map)
          (map (fn [k] [k (get freqs k 0)]))
          disposition-keys)))

(defn summarize-records
  "Aggregates classified node `records` into the canonical rationale summary
  map and redacts it via `citena.privacy/redact-provenance` unless
  `:show-private true`. Optional `entry-fn` projects each record before
  inclusion (default `identity`)."
  ([records opts]
   (summarize-records records identity opts))
  ([records entry-fn opts]
   (let [by-disp (group-by :disposition records)
         raw {:included_maintainer_reasons
              (into []
                    (keep (fn [r]
                            (when (and (:included? r) (has-maintainer-rationale? r))
                              (entry-fn r))))
                    records)
              :non_included (into [] (comp (filter #(not (:included? %))) (map entry-fn)) records)
              :omitted (mapv entry-fn (get by-disp :omitted []))
              :rejected (mapv entry-fn (get by-disp :rejected []))
              :superseded (mapv entry-fn (get by-disp :superseded []))
              :citation_reasons (into [] (mapcat :citation_reasons) records)
              :non_included_citations (into [] (mapcat :non_included_citations) records)
              :rejected_alternatives (into [] (mapcat :rejected_alternatives) records)}]
     (privacy/redact-provenance raw opts))))

(defn partition-nodes
  "Classifies every node in `nodes` (a vector/sequence of node maps or a map
  keyed by node ID) and partitions outputs cleanly into:

  - `:primary`: sanitized entries for `:included` nodes only (with
    non-included citations filtered out), guaranteed free of `:maintainer`
    reasons, non-included dispositions, and `rejected_alternatives`. When
    `:include-agent-reasons? true`, `:agent_reasons` appears on both the entry
    map and its sanitized `:node`.
  - `:rationale`: maintainer rationale (including citation-level reasons),
    non-included nodes and citations, and `rejected_alternatives` for
    `rationale.md` (redacted via `citena.privacy/redact-provenance` unless
    `:show-private true`).
  - `:provenance`: full classified records for `provenance.json` (redacted via
    `citena.privacy/redact-provenance` unless `:show-private true`).
  - `:dispositions`: internal map of effective disposition keyword to raw
    classified entries (carrying unredacted `:node` maps for composition, not
    intended for direct public serialization).
  - `:counts`: insertion-ordered `array-map` of per-disposition counts."
  ([nodes]
   (partition-nodes nodes {}))
  ([nodes opts]
   (result/let-ok [node-vec (normalize-nodes nodes)
                   :let [include-agent? (true? (:include-agent-reasons? opts))]
                   entries (result/collect
                            (map-indexed
                             (fn [idx node]
                               (result/map-error-path (classify-node node opts) [idx]))
                             node-vec))]
     (let [by-disp (reduce (fn [acc entry]
                             (update acc (:disposition entry) conj entry))
                           {:included [] :omitted [] :rejected [] :superseded []}
                           entries)
           primary (mapv (fn [entry]
                           (let [sanitized (sanitize-node (:node entry)
                                                          {:include-agent-reasons? include-agent?
                                                           :agent-reasons (:agent_reasons entry)})]
                             (cond-> {:id (:id entry)
                                      :disposition :included
                                      :node sanitized}
                               (and include-agent? (seq (:agent_reasons entry)))
                               (assoc :agent_reasons (:agent_reasons entry)))))
                         (:included by-disp))
           provenance-raw {:nodes (mapv rationale-entry entries)}]
       (result/ok {:primary primary
                   :rationale (summarize-records entries rationale-entry opts)
                   :provenance (privacy/redact-provenance provenance-raw opts)
                   :dispositions by-disp
                   :counts (disposition-counts entries)})))))
