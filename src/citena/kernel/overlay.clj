(ns citena.kernel.overlay
  "Pure evidence/anchor kernel overlay resolution merging claim-level citation
  overrides over `sources.yaml` entries and effective volatility policies.

  Contains zero imports from epistemic-graph, IR, composition, view-model, or
  emitter layers."
  (:require
   [citena.policy :as policy]
   [citena.result :as result]
   [medley.core :as medley]))

(defn normalize-source-witness
  "Returns `witness` with `:witness_id` defaulted to `source-id` when omitted."
  [source-id witness]
  (if (and (map? witness) (not (contains? witness :witness_id)))
    (assoc witness :witness_id source-id)
    witness))

(defn overlay-citation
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
                                                  :quote_sha256
                                                  :normalizer)
                            (or output-scope-changed? container-changed? extraction-changed?)
                            (dissoc :container_exact_sha256
                                    :container_norm_sha256
                                    :quote_sha256
                                    :normalizer)
                            span-changed? (dissoc :quote_sha256))
         merged-hashes (merge inherited-hashes (:hashes citation))
         hashes (when (seq merged-hashes) merged-hashes)
         normalizer (or (:normalizer citation-policy)
                        (:normalizer source-policy)
                        (:normalizer source-entry))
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
                            :normalizer normalizer
                            :witness witness
                            :work_id (:work_id witness)
                            :work work
                            :effective_policy citation-policy)
         (assoc :anchor anchor)))))

(defn merge-source-overlay
  "Resolves a citation map against an optional `sources` catalog map
  (`source_id` -> entry) and optional volatility profile options, merging
  claim-level `:path`, `:output_scope`, `:container`, `:span`, `:hashes`, and
  `:check_policy` overlays over base source defaults and applying effective
  HTML DOM exclusions."
  ([sources-map citation]
   (merge-source-overlay sources-map citation {}))
  ([sources-map citation opts]
   (let [source-id (:source_id citation)
         entry (get sources-map source-id)]
     (if (and (some? sources-map) (nil? entry))
       (result/err :drift/source-missing
                   (str "Unknown source_id: " source-id)
                   [:source_id])
       (let [policy-res (policy/resolve-effective-policy
                         {:all-profiles (:all-profiles opts)
                          :profiles (:profiles opts)
                          :base-profiles (:base-profiles opts)
                          :source-entry entry
                          :citation citation
                          :max-ignore-span-chars (:max-ignore-span-chars opts)})]
         (if (result/err? policy-res)
           policy-res
           (let [effective-policy (:value policy-res)
                 witness (normalize-source-witness source-id (:witness entry))
                 merged-path (or (:path citation)
                                 (:path entry)
                                 (:path witness)
                                 (get-in entry [:snapshot :path]))
                 merged-output-scope (if (contains? citation :output_scope)
                                       (:output_scope citation)
                                       (:output_scope entry))
                 declared-container (if (contains? citation :container)
                                      (:container citation)
                                      (:container entry))
                 effective-container (policy/effective-container declared-container effective-policy)
                 extraction-pol (policy/extraction-policy declared-container effective-policy)
                 merged-span (if (contains? citation :span)
                               (:span citation)
                               (:span entry))
                 merged-hashes (if (contains? citation :hashes)
                                 (:hashes citation)
                                 (:hashes entry))
                 effective-normalizer (or (:normalizer effective-policy)
                                          (:normalizer entry))]
             (result/ok
              (medley/assoc-some {:source_id source-id
                                  :disposition (:disposition citation)
                                  :citation_id (:citation_id citation)
                                  :pinned_text (:pinned_text citation)
                                  :pinned_container_text (:pinned_container_text citation)
                                  :effective_policy effective-policy
                                  :extraction_policy extraction-pol}
                                 :normalizer effective-normalizer
                                 :witness witness
                                 :snapshot (:snapshot entry)
                                 :path merged-path
                                 :output_scope merged-output-scope
                                 :declared_container declared-container
                                 :container effective-container
                                 :span merged-span
                                 :hashes merged-hashes)))))))))
