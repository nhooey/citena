(ns citena.view-model
  "Pure deterministic `:citena/ViewModel` (`view-model.json`) builder joining
  the epistemic graph (`citena.epistemic.query/ground-closure`), 4-state drift
  report (with unified diffs), evaluated observation ledgers, optional `norma`
  v`1.0` `effective-enforcement.yaml` badges, and deduplicated W3C/Robust-Links
  `pin_cite_cards` with zero implicit filesystem, clock, or network I/O."
  (:require
   [citena.defaults :as defaults]
   [citena.epistemic.query :as epistemic-query]
   [citena.hash :as hash]
   [citena.ir :as ir]
   [citena.kernel.overlay :as overlay]
   [citena.privacy :as privacy]
   [citena.result :as result]
   [citena.schema :as schema]
   [clojure.string :as string]
   [medley.core :as medley]))

(def ^:private origin-keys
  [:cited :original :uncited])

(def ^:private drift-status-keys
  [:fresh :ambient_update :context_drift :quote_drift :unanchored])

(def ^:private drift-severity-order
  [:quote_drift :context_drift :unanchored :ambient_update :fresh])

(def ^:private drift-severity-rank
  (into {} (map-indexed (fn [i k] [k i])) drift-severity-order))

(def ^:private enforcement-mode-keys
  [:blocking :advisory :prompt_only])

(def ^:private enforcement-strength-rank
  {:deterministic 0
   :bypassable_deterministic 1
   :hybrid 2
   :inferential 3
   :human_gate 4})

(def ^:private wiring-status-rank
  {:verified 0
   :unverified 1
   :missing 2})

(def ^:private fail-policy-rank
  {:fail_closed 0
   :fail_open 1})

(def ^:private container-node-kinds
  #{:section :combine})

(defn- non-blank-string?
  [x]
  (and (string? x) (not (string/blank? x))))

(defn- key->str
  [k]
  (cond
    (string? k) k
    (keyword? k) (name k)
    :else (str k)))

(defn- field-val
  [m kw]
  (when (and (map? m) (seq m))
    (if (sorted? m)
      (let [sample-k (key (first m))]
        (cond
          (keyword? sample-k) (get m kw)
          (string? sample-k) (get m (name kw))
          :else nil))
      (if (contains? m kw)
        (get m kw)
        (get m (name kw))))))

(defn- ->kw
  [v]
  (cond
    (keyword? v) v
    (non-blank-string? v) (keyword v)
    :else nil))

;; ---------------------------------------------------------------------------
;; W3C selector canonicalization & PinCiteCard construction
;; ---------------------------------------------------------------------------

(defn- canonicalize-bound
  [bound]
  (if (map? bound)
    (assoc bound :type "TextQuoteSelector")
    bound))

(defn- canonicalize-span
  [span]
  (when (map? span)
    (cond
      (contains? span :exact)
      (assoc span :type "TextQuoteSelector")

      (or (contains? span :startSelector) (contains? span :endSelector))
      (cond-> (assoc span :type "RangeSelector")
        (map? (:startSelector span)) (update :startSelector canonicalize-bound)
        (map? (:endSelector span)) (update :endSelector canonicalize-bound))

      :else span)))

(defn- canonicalize-container
  [container]
  (when (map? container)
    (if (= :css (:kind container))
      (cond-> (assoc container :type "CssSelector")
        (map? (:refinedBy container)) (update :refinedBy canonicalize-span))
      container)))

(defn- extract-span-excerpt
  [span]
  (when (map? span)
    (cond
      (non-blank-string? (:exact span))
      (:exact span)

      (and (map? (:startSelector span)) (map? (:endSelector span)))
      (let [s (:exact (:startSelector span))
            e (:exact (:endSelector span))]
        (when (and (non-blank-string? s) (non-blank-string? e))
          (str s " ... " e)))

      :else nil)))

(defn- pin-cite-identity
  [source-id path container span hashes]
  (medley/assoc-some {:source_id source-id}
                     :path path
                     :container container
                     :span span
                     :hashes hashes))

(defn- compute-pin-cite-id
  [source-id identity-map base-identity-map]
  (if (= identity-map base-identity-map)
    source-id
    (let [digest (hash/sha256-canonical-json identity-map)
          hex (subs digest (count "sha256:"))]
      (str source-id "#" (subs hex 0 12)))))

(defn- redact-span
  [span excerpt-placeholder]
  (when (map? span)
    (let [redact-bound (fn [b]
                         (if (map? b)
                           (cond-> b
                             (contains? b :exact) (assoc :exact excerpt-placeholder)
                             (contains? b :prefix) (assoc :prefix excerpt-placeholder)
                             (contains? b :suffix) (assoc :suffix excerpt-placeholder))
                           b))]
      (cond-> span
        (contains? span :exact) (assoc :exact excerpt-placeholder)
        (contains? span :prefix) (assoc :prefix excerpt-placeholder)
        (contains? span :suffix) (assoc :suffix excerpt-placeholder)
        (map? (:startSelector span)) (update :startSelector redact-bound)
        (map? (:endSelector span)) (update :endSelector redact-bound)))))

(defn- redact-container
  [container excerpt-placeholder]
  (if (and (map? container) (map? (:refinedBy container)))
    (update container :refinedBy redact-span excerpt-placeholder)
    container))

(defn- redact-work-for-private-card
  [work path-placeholder]
  (if (and (map? work) (contains? work :url))
    (assoc work :url path-placeholder)
    work))

(defn- redact-pin-cite-card
  [card {:keys [show-private path-placeholder excerpt-placeholder]}]
  (if (or show-private (not (privacy/private-witness? card)))
    card
    (-> card
        (cond-> (contains? card :path) (assoc :path path-placeholder)
                (contains? card :url) (assoc :url path-placeholder)
                (contains? card :version_url) (assoc :version_url path-placeholder)
                (contains? card :excerpt) (assoc :excerpt excerpt-placeholder)
                (map? (:span card)) (update :span redact-span excerpt-placeholder)
                (map? (:container card)) (update :container redact-container excerpt-placeholder)
                (map? (:work card)) (update :work redact-work-for-private-card path-placeholder))
        (assoc :redacted true))))

(defn- build-pin-cite-card
  [source-id source-entry witness work citation privacy-cfg]
  (let [base-path (or (:path source-entry) (:path witness) (get-in source-entry [:snapshot :path]))
        base-container (canonicalize-container (:container source-entry))
        base-span (canonicalize-span (:span source-entry))
        base-hashes (:hashes source-entry)
        base-identity (pin-cite-identity source-id base-path base-container base-span base-hashes)
        resolved (when (some? citation)
                   (overlay/overlay-citation (or source-entry {}) witness work citation))
        eff-path (or (:path resolved) base-path)
        eff-container (canonicalize-container (if (some? resolved) (:container resolved) (:container source-entry)))
        eff-span (canonicalize-span (if (some? resolved) (:span resolved) (:span source-entry)))
        eff-hashes (if (some? resolved) (:hashes resolved) base-hashes)
        identity-map (pin-cite-identity source-id eff-path eff-container eff-span eff-hashes)
        pin-cite-id (compute-pin-cite-id source-id identity-map base-identity)
        excerpt (or (when (non-blank-string? (:pinned_text citation)) (:pinned_text citation))
                    (when (non-blank-string? (:quote citation)) (:quote citation))
                    (extract-span-excerpt eff-span)
                    (extract-span-excerpt (:refinedBy eff-container)))
        url (or (:url witness) (:presentation_url witness) (:url work))
        version-url (:version_url witness)
        version-date (:version_date witness)
        title (or (:title work) (:title witness) source-id)
        authors (or (:authors work) (:authors witness))
        year (or (:year work) (:year witness))
        raw-card (medley/assoc-some {:pin_cite_id pin-cite-id
                                     :source_id source-id}
                                    :witness_id (:witness_id witness)
                                    :kind (:kind witness)
                                    :work_id (:work_id witness)
                                    :work work
                                    :title title
                                    :authors (when (seq authors) (vec authors))
                                    :year year
                                    :path eff-path
                                    :container eff-container
                                    :span eff-span
                                    :excerpt excerpt
                                    :hashes eff-hashes
                                    :url url
                                    :version_url version-url
                                    :version_date version-date
                                    :visibility (:visibility witness)
                                    :private (:private witness)
                                    :copyrighted (:copyrighted witness))]
    [pin-cite-id (redact-pin-cite-card raw-card privacy-cfg)]))

;; ---------------------------------------------------------------------------
;; Norma v1.0 effective-enforcement.yaml index & badge join
;; ---------------------------------------------------------------------------

(defn- normalize-traces-to-list
  [v]
  (cond
    (non-blank-string? v) [v]
    (sequential? v) (into [] (filter non-blank-string?) v)
    :else []))

(defn- index-enforcement
  [enforcement]
  (if-not (map? enforcement)
    nil
    (let [raw-summary (or (field-val enforcement :rule_summary) {})
          raw-targets (or (field-val enforcement :targets) {})
          placements-by-rule
          (reduce-kv
           (fn [acc _target-id buckets-map]
             (if-not (map? buckets-map)
               acc
               (reduce-kv
                (fn [acc2 _bucket entries]
                  (if-not (sequential? entries)
                    acc2
                    (reduce
                     (fn [acc3 entry]
                       (if-not (map? entry)
                         acc3
                         (let [rid (some-> (field-val entry :rule_id) key->str)
                               mode (some-> (field-val entry :mode) key->str)]
                           (if (and (non-blank-string? rid) (not= "off" mode))
                             (let [stage (some-> (field-val entry :stage) key->str)
                                   tool (some-> (field-val entry :tool) key->str)]
                               (-> acc3
                                   (update-in [rid :stages] (fnil conj #{}) stage)
                                   (update-in [rid :tools] (fnil conj #{}) tool)
                                   (update-in [rid :modes] (fnil conj #{}) mode)))
                             acc3))))
                     acc2
                     entries)))
                acc
                buckets-map)))
           {}
           raw-targets)
          rule-summaries
          (reduce-kv
           (fn [acc raw-rid raw-entry]
             (if-not (map? raw-entry)
               acc
               (let [rid (key->str raw-rid)
                     enforced (into [] (keep #(when (some? %) (key->str %)))
                                    (or (field-val raw-entry :enforced_buckets) []))
                     advisory (into [] (keep #(when (some? %) (key->str %)))
                                    (or (field-val raw-entry :advisory_buckets) []))
                     ws (->kw (field-val raw-entry :wiring_status))
                     fp (->kw (field-val raw-entry :fail_policy))
                     hs (->kw (field-val raw-entry :highest_strength))
                     prov-ref (some-> (field-val raw-entry :provenance_ref) key->str)
                     traces (normalize-traces-to-list (field-val raw-entry :traces_to))]
                 (assoc acc rid {:rule_id rid
                                 :enforced_buckets enforced
                                 :advisory_buckets advisory
                                 :wiring_status ws
                                 :fail_policy fp
                                 :highest_strength hs
                                 :provenance_ref prov-ref
                                 :traces_to traces}))))
           {}
           raw-summary)
          reverse-ref-index
          (reduce-kv
           (fn [acc rid {:keys [provenance_ref traces_to]}]
             (let [refs (cond-> (vec traces_to)
                          (non-blank-string? provenance_ref) (conj provenance_ref))]
               (reduce (fn [m r] (update m r (fnil conj #{}) rid)) acc refs)))
           {}
           rule-summaries)]
      {:rule-summaries rule-summaries
       :placements-by-rule placements-by-rule
       :reverse-ref-index reverse-ref-index})))

(defn- classify-single-rule-mode
  [summary placements]
  (let [enforced (:enforced_buckets summary)
        advisory (:advisory_buckets summary)
        ws (:wiring_status summary)
        fp (:fail_policy summary)
        has-active-placements? (boolean (seq (:modes placements)))]
    (cond
      (and (seq enforced)
           (= :verified ws)
           (= :fail_closed fp))
      :blocking

      (or (seq enforced) (seq advisory) has-active-placements?)
      :advisory

      :else
      :prompt_only)))

(defn- best-by-rank
  [rank-map values]
  (when (seq values)
    (first (sort-by #(get rank-map % Long/MAX_VALUE) values))))

(defn- node-candidate-rule-ids
  [node ir-node closure]
  (let [ext-rule-id (or (:rule_id ir-node)
                        (:rule_id node)
                        (get-in ir-node [:extensions :rule_id]))
        direct-targets (concat (epistemic-query/node-trace-targets node)
                               (when ir-node (epistemic-query/node-trace-targets ir-node)))
        via-nodes (:via_nodes closure)]
    (vec (distinct (filter non-blank-string?
                           (concat [(:id node) ext-rule-id]
                                   direct-targets
                                   via-nodes))))))

(defn- build-enforcement-badge
  [enf-index node ir-node closure]
  (if (nil? enf-index)
    {:mode :prompt_only
     :rule_ids []
     :stages []
     :tools []}
    (let [{:keys [rule-summaries placements-by-rule reverse-ref-index]} enf-index
          candidates (node-candidate-rule-ids node ir-node closure)
          direct-matches (filter #(or (contains? rule-summaries %)
                                      (contains? placements-by-rule %))
                                 candidates)
          reverse-matches (mapcat #(get reverse-ref-index %) candidates)
          matched-rids (vec (sort (distinct (concat direct-matches reverse-matches))))]
      (if (empty? matched-rids)
        {:mode :prompt_only
         :rule_ids []
         :stages []
         :tools []}
        (let [per-rule (mapv (fn [rid]
                               (let [s (get rule-summaries rid)
                                     p (get placements-by-rule rid)]
                                 {:rule_id rid
                                  :summary s
                                  :placements p
                                  :mode (classify-single-rule-mode s p)}))
                             matched-rids)
              overall-mode (cond
                             (some #(= :blocking (:mode %)) per-rule) :blocking
                             (some #(= :advisory (:mode %)) per-rule) :advisory
                             :else :prompt_only)
              strengths (keep #(get-in % [:summary :highest_strength]) per-rule)
              wirings (keep #(get-in % [:summary :wiring_status]) per-rule)
              fail-policies (keep #(get-in % [:summary :fail_policy]) per-rule)
              stages (->> per-rule
                          (mapcat #(get-in % [:placements :stages]))
                          (filter non-blank-string?)
                          distinct
                          sort
                          vec)
              tools (->> per-rule
                         (mapcat #(get-in % [:placements :tools]))
                         (filter non-blank-string?)
                         distinct
                         sort
                         vec)
              buckets (->> per-rule
                           (mapcat #(concat (get-in % [:summary :enforced_buckets])
                                            (get-in % [:summary :advisory_buckets])))
                           (filter non-blank-string?)
                           distinct
                           sort
                           vec)]
          (medley/assoc-some
           {:mode overall-mode
            :rule_ids matched-rids
            :stages stages
            :tools tools}
           :highest_strength (best-by-rank enforcement-strength-rank strengths)
           :wiring_status (best-by-rank wiring-status-rank wirings)
           :fail_policy (best-by-rank fail-policy-rank fail-policies)
           :buckets (when (seq buckets) buckets)))))))

;; ---------------------------------------------------------------------------
;; Drift badge aggregation
;; ---------------------------------------------------------------------------

(defn- index-drift-report
  [drift-report]
  (let [results (vec (or (:results drift-report) []))]
    {:by-citation-id (into {}
                           (keep (fn [item]
                                   (when-let [cid (:citation_id item)]
                                     [cid item])))
                           results)
     :by-source-id (reduce (fn [acc item]
                             (if-let [sid (:source_id item)]
                               (update acc sid (fnil conj []) item)
                               acc))
                           {}
                           results)}))

(defn- drift-item->citation-drift
  [d pin-cite-id]
  (medley/assoc-some {:source_id (:source_id d)
                      :status (:status d)
                      :failed (boolean (:failed d))}
                     :citation_id (:citation_id d)
                     :pin_cite_id pin-cite-id
                     :reason (:reason d)
                     :outer_churn_suppressed (:outer_churn_suppressed d)
                     :rewrap_only (:rewrap_only d)
                     :message (:message d)
                     :diff (:diff d)
                     :redacted (:redacted d)))

(defn- build-drift-badge
  [drift-index direct-cit-entries ground-source-ids source->pin-cite-id]
  (let [{:keys [by-citation-id by-source-id]} drift-index
        direct-matches (into []
                             (keep (fn [{:keys [citation-id source-id pin-cite-id]}]
                                     (when-let [d (or (when citation-id (get by-citation-id citation-id))
                                                      (first (get by-source-id source-id)))]
                                       [d (or pin-cite-id (get source->pin-cite-id source-id))])))
                             direct-cit-entries)
        matches (if (seq direct-matches)
                  direct-matches
                  (into []
                        (mapcat (fn [sid]
                                  (map (fn [d] [d (get source->pin-cite-id sid)])
                                       (get by-source-id sid))))
                        ground-source-ids))]
    (if (empty? matches)
      {:status :unanchored
       :failed false}
      (let [sorted (sort-by (fn [[d _]]
                              [(get drift-severity-rank (:status d) Long/MAX_VALUE)
                               (if (some? (:diff d)) 0 1)
                               (or (:citation_id d) "")
                               (or (:source_id d) "")])
                            matches)
            [worst _] (first sorted)
            any-failed? (boolean (some (comp :failed first) matches))
            any-redacted? (boolean (some (comp :redacted first) matches))
            cit-drifts (mapv (fn [[d pid]] (drift-item->citation-drift d pid)) sorted)]
        (medley/assoc-some {:status (:status worst)
                            :failed any-failed?}
                           :reason (:reason worst)
                           :outer_churn_suppressed (:outer_churn_suppressed worst)
                           :rewrap_only (:rewrap_only worst)
                           :message (:message worst)
                           :diff (:diff worst)
                           :citations (when (seq cit-drifts) cit-drifts)
                           :redacted (when any-redacted? true))))))

;; ---------------------------------------------------------------------------
;; Diverge notes, reasons, breadcrumbs, rendered text, and summaries
;; ---------------------------------------------------------------------------

(defn- collect-diverge-notes
  [node]
  (->> (:citations node)
       (filter #(= :diverge (:mode %)))
       (mapcat (fn [c]
                 (concat (when (non-blank-string? (:notes c)) [(:notes c)])
                         (keep #(when (non-blank-string? (:text %)) (:text %))
                               (:reasons c)))))
       distinct
       vec))

(defn- split-node-reasons
  [node]
  (let [reasons (vec (or (:reasons node) []))]
    {:maintainer (filterv #(= :maintainer (:audience %)) reasons)
     :agent (filterv #(= :agent (:audience %)) reasons)}))

(defn- enrich-breadcrumb
  [bc nodes]
  (let [target-node (when (= :node (:target_kind bc))
                      (get nodes (:to bc)))
        diverge (when target-node (collect-diverge-notes target-node))
        alts (when (and target-node (seq (:rejected_alternatives target-node)))
               (vec (:rejected_alternatives target-node)))]
    (medley/assoc-some
     (select-keys bc [:from :to :depth :target_kind :relation :warrant
                      :reasons :maintainer_reasons :agent_reasons :redacted])
     :diverge_notes (when (seq diverge) diverge)
     :rejected_alternatives (when (seq alts) alts))))

(defn- summarize-body
  [title body]
  (let [first-line (when (non-blank-string? body)
                     (->> (string/split-lines body)
                          (map string/trim)
                          (remove string/blank?)
                          first))]
    (or first-line
        (when (non-blank-string? title) (string/trim title)))))

(defn- collect-assembled-bodies
  [assembled]
  (letfn [(walk-tree [nodes acc]
            (reduce (fn [m node]
                      (let [m1 (if (some? (:id node))
                                 (assoc m (:id node) (:rendered node))
                                 m)]
                        (if (seq (:children node))
                          (walk-tree (:children node) m1)
                          m1)))
                    acc
                    nodes))]
    (walk-tree (or (:tree assembled) []) {})))

(defn- collect-assembled-records
  [assembled]
  (into {}
        (keep (fn [rec]
                (when-let [id (:id rec)]
                  [id rec])))
        (or (:records assembled) [])))

(defn- summarize-items
  [items]
  (let [origin-freqs (frequencies (map :origin items))
        drift-freqs (frequencies (map #(get-in % [:drift_badge :status]) items))
        enf-freqs (frequencies (map #(get-in % [:enforcement_badge :mode]) items))]
    {:total (count items)
     :origin (into (array-map) (map (fn [k] [k (get origin-freqs k 0)])) origin-keys)
     :drift (into (array-map) (map (fn [k] [k (get drift-freqs k 0)])) drift-status-keys)
     :enforcement (into (array-map) (map (fn [k] [k (get enf-freqs k 0)])) enforcement-mode-keys)}))

(defn- format-ledger-entries
  [ledgers]
  (->> (or ledgers [])
       (map (fn [l]
              (medley/assoc-some {:summary (select-keys (:summary l)
                                                        [:total :confirmed :changed :inconclusive
                                                         :expired :hash_drifted :hash_missing
                                                         :release_triggered])}
                                 :ledger_id (:ledger_id l)
                                 :as_of (:as_of l))))
       (sort-by #(or (:ledger_id %) ""))
       vec))

(defn- container-emits-item?
  [ir-node rendered-body]
  (boolean
   (or (non-blank-string? rendered-body)
       (non-blank-string? (:body ir-node))
       (seq (:citations ir-node))
       (seq (:traces_to ir-node))
       (seq (:witness_ids ir-node))
       (some? (:origin ir-node))
       (seq (:rejected_alternatives ir-node))
       (and (empty? (:children ir-node))
            (seq (:reasons ir-node))))))

(defn- scrub-view-model-strings
  [vm priv-paths placeholder]
  (if (empty? priv-paths)
    vm
    (let [scrub-str #(privacy/scrub-string % priv-paths placeholder)
          scrub-vec #(mapv scrub-str %)
          scrub-item (fn [item]
                       (cond-> item
                         (string? (:body item)) (update :body scrub-str)
                         (seq (:diverge_notes item)) (update :diverge_notes scrub-vec)
                         (seq (:reasoning_breadcrumbs item))
                         (update :reasoning_breadcrumbs
                                 (fn [bcs]
                                   (mapv (fn [bc]
                                           (cond-> bc
                                             (seq (:diverge_notes bc))
                                             (update :diverge_notes scrub-vec)))
                                         bcs)))))
          scrubbed (privacy/scrub-private-strings vm priv-paths placeholder)]
      (update scrubbed :items #(mapv scrub-item %)))))

;; ---------------------------------------------------------------------------
;; Public pure builder
;; ---------------------------------------------------------------------------

(defn build-view-model
  "Derives a deterministic, Malli-validated `:citena/ViewModel` from validated
  epistemic graph, optional IR / assembled document context, drift report,
  evaluated ledgers, and optional `norma` v`1.0` `effective-enforcement.yaml`.

  Performs zero implicit filesystem, clock, or network I/O. Redacts private and
  copyrighted witnesses and scrubs private paths via `citena.privacy` unless
  `:show-private true`.

  Returns a `citena.result` envelope holding the validated `:citena/ViewModel`."
  ([input]
   (build-view-model input {}))
  ([input opts]
   (if-not (map? input)
     (result/err :view-model/invalid-input "View model input must be a map")
     (let [config (:config input)
           show-private? (true? (if (contains? opts :show-private)
                                  (:show-private opts)
                                  (get-in config [:privacy :show_private] false)))
           privacy-defaults (merge (defaults/section :privacy) (:privacy config))
           path-placeholder (or (:redacted_path_placeholder privacy-defaults)
                                "[redacted-local-file]")
           excerpt-placeholder (or (:redacted_excerpt_placeholder privacy-defaults)
                                   "[redacted-excerpt]")
           privacy-cfg {:show-private show-private?
                        :path-placeholder path-placeholder
                        :excerpt-placeholder excerpt-placeholder}
           graph (or (:graph input) {})
           indexed (epistemic-query/ensure-indexed graph)
           works (:works indexed)
           sources (:sources indexed)
           witnesses (:witnesses indexed)
           nodes (:nodes indexed)
           closure-all (epistemic-query/ground-closure indexed {:show-private show-private?})
           closure-nodes (:nodes closure-all)
           drift-index (index-drift-report (:drift-report input))
           enforcement (if (contains? opts :enforcement)
                         (:enforcement opts)
                         (:enforcement input))
           enf-index (index-enforcement enforcement)
           ir-doc (:ir input)
           assembled (:assembled input)
           rendered-by-id (collect-assembled-bodies assembled)
           assembled-recs (collect-assembled-records assembled)
           ir-node-by-id (when ir-doc
                           (into {}
                                 (map (fn [{:keys [node]}] [(:id node) node]))
                                 (ir/flatten-nodes ir-doc)))
           witness->sources (reduce (fn [acc sid]
                                      (let [w (overlay/normalize-source-witness sid (get-in sources [sid :witness]))]
                                        (if-let [wid (:witness_id w)]
                                          (update acc wid (fnil conj []) sid)
                                          acc)))
                                    {}
                                    (sort (keys sources)))
           cards-acc (atom (sorted-map))
           register-card! (fn [source-id citation]
                            (let [entry (get sources source-id)
                                  w (if entry
                                      (overlay/normalize-source-witness source-id (:witness entry))
                                      (get witnesses source-id))
                                  wk (when-let [wk-id (:work_id w)] (get works wk-id))
                                  [pid card] (build-pin-cite-card source-id entry w wk citation privacy-cfg)]
                              (swap! cards-acc assoc pid card)
                              pid))
           build-item
           (fn [node-id section-id section-path]
             (let [graph-node (get nodes node-id {:id node-id})
                   ir-node (get ir-node-by-id node-id)
                   assembled-rec (get assembled-recs node-id)
                   closure (get closure-nodes node-id
                                {:node_id node-id
                                 :origin (if (= :original (:origin graph-node)) :original :uncited)
                                 :ground_witness_ids []
                                 :ground_source_ids []
                                 :ground_work_ids []
                                 :via_nodes []
                                 :reasoning_breadcrumbs []})
                   raw-cits (vec (or (:citations ir-node) (:citations graph-node) []))
                   direct-cit-entries
                   (vec (map-indexed
                         (fn [idx c]
                           (let [sid (:source_id c)
                                 cid (or (:id c)
                                         (:citation_id c)
                                         (str node-id "#" idx))
                                 pid (when sid (register-card! sid c))]
                             {:citation-id cid
                              :source-id sid
                              :pin-cite-id pid}))
                         raw-cits))
                   ;; Collect transitive pin-cites from ancestor nodes in breadcrumb order,
                   ;; then any remaining ground sources / witnesses referenced directly.
                   ancestor-order (vec (distinct (keep (fn [bc]
                                                         (when (= :node (:target_kind bc))
                                                           (:to bc)))
                                                       (:reasoning_breadcrumbs closure))))
                   transitive-cit-pids
                   (into []
                         (mapcat (fn [aid]
                                   (let [anode (or (get ir-node-by-id aid) (get nodes aid))]
                                     (keep (fn [c]
                                             (when-let [sid (:source_id c)]
                                               (register-card! sid c)))
                                           (:citations anode)))))
                         ancestor-order)
                   covered-sources (into #{}
                                         (keep #(get-in @cards-acc [% :source_id]))
                                         (concat (keep :pin-cite-id direct-cit-entries)
                                                 transitive-cit-pids))
                   extra-source-pids
                   (into []
                         (keep (fn [sid]
                                 (when-not (contains? covered-sources sid)
                                   (register-card! sid nil))))
                         (:ground_source_ids closure))
                   covered-witnesses (into #{}
                                           (keep #(get-in @cards-acc [% :witness_id]))
                                           (concat (keep :pin-cite-id direct-cit-entries)
                                                   transitive-cit-pids
                                                   extra-source-pids))
                   extra-witness-pids
                   (into []
                         (keep (fn [wid]
                                 (when-not (contains? covered-witnesses wid)
                                   (let [sid (or (first (get witness->sources wid)) wid)]
                                     (register-card! sid nil)))))
                         (:ground_witness_ids closure))
                   pin-cite-ids (vec (distinct (concat (keep :pin-cite-id direct-cit-entries)
                                                       transitive-cit-pids
                                                       extra-source-pids
                                                       extra-witness-pids)))
                   source->pin-cite-id (reduce (fn [m pid]
                                                 (let [sid (get-in @cards-acc [pid :source_id])]
                                                   (if (and sid (not (contains? m sid)))
                                                     (assoc m sid pid)
                                                     m)))
                                               {}
                                               pin-cite-ids)
                   drift-badge (build-drift-badge drift-index
                                                  direct-cit-entries
                                                  (:ground_source_ids closure)
                                                  source->pin-cite-id)
                   enf-badge (build-enforcement-badge enf-index graph-node ir-node closure)
                   breadcrumbs (mapv #(enrich-breadcrumb % nodes)
                                     (or (:reasoning_breadcrumbs closure) []))
                   {:keys [maintainer agent]} (if assembled-rec
                                                {:maintainer (vec (or (:maintainer_reasons assembled-rec) []))
                                                 :agent (vec (or (:agent_reasons assembled-rec) []))}
                                                (split-node-reasons (or ir-node graph-node)))
                   diverge-notes (collect-diverge-notes (or ir-node graph-node))
                   rejected-alts (vec (or (:rejected_alternatives ir-node)
                                          (:rejected_alternatives graph-node)
                                          []))
                   title (or (:title ir-node) (:title graph-node))
                   rendered-body (let [rb (get rendered-by-id node-id)]
                                   (cond
                                     (non-blank-string? rb) rb
                                     (non-blank-string? (:body ir-node)) (:body ir-node)
                                     (non-blank-string? (:quote ir-node)) (:quote ir-node)
                                     (non-blank-string? (:text graph-node)) (:text graph-node)
                                     (non-blank-string? (:claim graph-node)) (:claim graph-node)
                                     :else nil))
                   summary-text (summarize-body title rendered-body)
                   disposition (or (:disposition assembled-rec)
                                   (:disposition ir-node)
                                   (:disposition graph-node)
                                   :included)
                   verification-status (or (:verification_status ir-node)
                                           (:verification_status graph-node))
                   kind-str (when-let [k (or (:kind ir-node) (:kind graph-node))]
                              (key->str k))]
               (medley/assoc-some
                {:id node-id
                 :disposition disposition
                 :origin (:origin closure)
                 :ground_witness_ids (vec (or (:ground_witness_ids closure) []))
                 :ground_source_ids (vec (or (:ground_source_ids closure) []))
                 :ground_work_ids (vec (or (:ground_work_ids closure) []))
                 :pin_cite_ids pin-cite-ids
                 :reasoning_breadcrumbs breadcrumbs
                 :maintainer_reasons maintainer
                 :agent_reasons agent
                 :diverge_notes diverge-notes
                 :rejected_alternatives rejected-alts
                 :drift_badge drift-badge
                 :enforcement_badge enf-badge}
                :kind kind-str
                :title title
                :section_id section-id
                :section_path (when (seq section-path) (vec section-path))
                :summary summary-text
                :body rendered-body
                :verification_status verification-status)))
           [sections items]
           (if ir-doc
             (letfn [(walk-ir [ir-nodes section-stack]
                       (reduce
                        (fn [{:keys [sections items direct-item-ids]} node]
                          (let [nid (:id node)
                                kind (:kind node)
                                parent-sec (peek section-stack)]
                            (if (contains? container-node-kinds kind)
                              (let [next-stack (conj section-stack nid)
                                    self-item (when (container-emits-item? node (get rendered-by-id nid))
                                                (build-item nid nid next-stack))
                                    child-out (walk-ir (or (:children node) []) next-stack)
                                    sec-direct-ids (cond-> []
                                                     self-item (conj (:id self-item))
                                                     true (into (:direct-item-ids child-out)))
                                    sec-items (cond-> []
                                                self-item (conj self-item)
                                                true (into (:items child-out)))
                                    section-map (medley/assoc-some
                                                 {:id nid
                                                  :item_ids sec-direct-ids
                                                  :summary (summarize-items sec-items)
                                                  :children (:sections child-out)}
                                                 :title (:title node)
                                                 :level (:level node))]
                                {:sections (conj sections section-map)
                                 :items (into items sec-items)
                                 :direct-item-ids direct-item-ids})
                              (let [item (build-item nid parent-sec section-stack)]
                                {:sections sections
                                 :items (conj items item)
                                 :direct-item-ids (conj direct-item-ids (:id item))}))))
                        {:sections [] :items [] :direct-item-ids []}
                        ir-nodes))]
               (let [res (walk-ir (:nodes ir-doc) [])]
                 [(:sections res) (:items res)]))
             [[] (mapv #(build-item % nil []) (sort (keys nodes)))])
           doc-meta (when ir-doc
                      (let [m (medley/assoc-some {}
                                                 :id (:id ir-doc)
                                                 :title (:title ir-doc)
                                                 :description (:description ir-doc)
                                                 :tags (when (seq (:tags ir-doc)) (vec (:tags ir-doc))))]
                        (when (seq m) m)))
           raw-vm (medley/assoc-some
                   {:schema_version 1
                    :summary (summarize-items items)
                    :sections sections
                    :items items
                    :pin_cite_cards @cards-acc
                    :ledgers (format-ledger-entries (:ledgers input))}
                   :document doc-meta)
           priv-paths (when-not show-private?
                        (let [records (conj (vec (vals nodes))
                                            {:citations (vec (:all-citations input))})]
                          (privacy/collect-private-paths sources witnesses records)))
           final-vm (if show-private?
                      raw-vm
                      (scrub-view-model-strings raw-vm priv-paths path-placeholder))]
       (schema/validate :citena/ViewModel final-vm)))))
