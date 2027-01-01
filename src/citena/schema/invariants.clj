(ns citena.schema.invariants
  "Cross-field semantic invariants applied after Malli structural validation,
  backing `citena.schema/validate`."
  (:require
   [citena.html :as html]
   [citena.path :as path]
   [citena.result :as result]))

(defn- check-hash-co-presence
  [path hashes]
  (let [has-exact? (contains? hashes :container_exact_sha256)
        has-norm? (contains? hashes :container_norm_sha256)]
    (if (not= has-exact? has-norm?)
      [(result/error :schema/incomplete-container-hashes
                     "container_exact_sha256 and container_norm_sha256 must either both be present or both be omitted"
                     path)]
      [])))

(defn- check-hash-pair
  [path container hashes {:keys [allow-inherited-container? missing-msg]}]
  (let [co-errs (check-hash-co-presence (conj path :hashes) hashes)]
    (if (seq co-errs)
      co-errs
      (let [has-container? (some? container)
            has-both? (and (contains? hashes :container_exact_sha256)
                           (contains? hashes :container_norm_sha256))]
        (cond
          (and has-container? (not has-both?))
          [(result/error :schema/missing-container-hashes
                         missing-msg
                         (conj path :hashes))]

          (and (not allow-inherited-container?) (not has-container?) has-both?)
          [(result/error :schema/unexpected-container-hashes
                         "Whole-file anchors without a container must omit container_exact_sha256 and container_norm_sha256"
                         (conj path :hashes))]

          :else [])))))

(defn- check-container-hash-pair
  "Validates bidirectional `container` <-> `container_*_sha256` pairing on
  self-contained records that cannot inherit a container from `sources.yaml`."
  [path container hashes]
  (check-hash-pair path container hashes
                   {:allow-inherited-container? false
                    :missing-msg "Anchors with a container must include both container_exact_sha256 and container_norm_sha256"}))

(defn check-overlay-hash-pair
  "Validates unresolved citation overlays: enforces co-presence and requires
  both container hashes when `:container` is present, while allowing omitted
  `:container` with both container hashes (inherited from `sources.yaml`)."
  [path container hashes]
  (check-hash-pair path container hashes
                   {:allow-inherited-container? true
                    :missing-msg "Citations with a container must include both container_exact_sha256 and container_norm_sha256"}))

(defn- check-output-scope
  [path scope]
  (if (and (map? scope) (= :columns (:kind scope)))
    (let [has-key-col? (contains? scope :key_column)
          has-row-key? (contains? scope :row_key)
          header-row (:header_row scope)
          has-header? (or (true? header-row) (and (integer? header-row) (pos? header-row)))
          named-col? (boolean (some string? (:columns scope)))
          named-key? (string? (:key_column scope))]
      (cond-> []
        (not= has-key-col? has-row-key?)
        (conj (result/error :schema/incomplete-row-filter
                            "columns output_scope requires key_column and row_key to either both be present or both be omitted"
                            path))

        (and (or named-col? named-key?) (not has-header?))
        (conj (result/error :schema/missing-header-row
                            "columns output_scope with named columns requires header_row to be true or a 1-based positive integer"
                            (conj path :header_row)))))
    []))

(defn- check-css-selector-list
  [path selectors]
  (if (sequential? selectors)
    (into []
          (keep-indexed (fn [idx sel]
                          (let [res (html/validate-css-selector sel (conj path idx))]
                            (when (result/err? res)
                              (result/error :schema/invalid-css-selector
                                            (-> res :errors first :message)
                                            (conj path idx))))))
          selectors)
    []))

(defn- check-css-container
  [path container]
  (if (and (map? container) (= :css (:kind container)))
    (vec (concat
          (when (contains? container :value)
            (let [res (html/validate-css-selector (:value container) (conj path :value))]
              (when (result/err? res)
                [(result/error :schema/invalid-css-selector
                               (-> res :errors first :message)
                               (conj path :value))])))
          (when (contains? container :exclude)
            (check-css-selector-list (conj path :exclude) (:exclude container)))))
    []))

(defn- check-policy-selectors
  [path policy]
  (if (map? policy)
    (vec (concat (when (contains? policy :html_exclude)
                   (check-css-selector-list (conj path :html_exclude) (:html_exclude policy)))
                 (when (contains? policy :html_exclude_extra)
                   (check-css-selector-list (conj path :html_exclude_extra) (:html_exclude_extra policy)))))
    []))

(defn- check-attestation
  [path att]
  (if (and (map? att)
           (= :ci_signed (:tier att))
           (not (contains? att :oidc_issuer))
           (not (contains? att :slsa_provenance_sha256)))
    [(result/error :schema/incomplete-ci-signed-attestation
                   "ci_signed attestation requires at least one of oidc_issuer or slsa_provenance_sha256"
                   path)]
    []))

(defn- check-witness-identity
  [path w]
  (when (map? w)
    (case (:kind w)
      :discussion
      (when-not (or (contains? w :message_id)
                    (contains? w :thread_uri)
                    (and (contains? w :repo) (contains? w :number)))
        [(result/error :schema/missing-discussion-identity
                       "discussion witness requires at least one of message_id, thread_uri, or (repo, number)"
                       path)])

      :change_request
      (when-not (or (contains? w :change_id)
                    (contains? w :thread_uri)
                    (and (contains? w :repo) (contains? w :number)))
        [(result/error :schema/missing-change-request-identity
                       "change_request witness requires at least one of change_id, thread_uri, or (repo, number)"
                       path)])

      nil)))

(defn- check-witness
  [path w]
  (vec (concat (check-witness-identity path w)
               (when (and (map? w) (contains? w :attestation))
                 (check-attestation (conj path :attestation) (:attestation w))))))

(defn- check-snapshot-excerpt
  [path ex]
  (if (map? ex)
    (let [has-lines? (contains? ex :lines)
          has-container? (contains? ex :container)
          mode-count (count (filter true? [has-lines? has-container?]))]
      (cond-> []
        (not= 1 mode-count)
        (conj (result/error :schema/invalid-snapshot-excerpt
                            "Snapshot excerpt must specify exactly one of lines or container"
                            path))

        (and has-lines?
             (vector? (:lines ex))
             (= 2 (count (:lines ex)))
             (< (second (:lines ex)) (first (:lines ex))))
        (conj (result/error :schema/invalid-excerpt-lines
                            "Snapshot excerpt lines [start, end] requires end >= start"
                            (conj path :lines)))

        has-container?
        (into (check-css-container (conj path :container) (:container ex)))))
    []))

(defn- check-snapshot-descriptor
  [path snap]
  (if (map? snap)
    (let [path-errs (if (contains? snap :path)
                      (let [res (path/normalize-relative-path (:path snap)
                                                              {:invalid-code :schema/invalid-snapshot-path
                                                               :escape-code :schema/invalid-snapshot-path
                                                               :label "Snapshot path"
                                                               :reject-directory-suffix? true})]
                        (if (result/err? res)
                          (mapv #(assoc % :path (conj path :path)) (:errors res))
                          []))
                      [])
          mode (:mode snap)
          ex (:excerpt snap)
          mode-errs (cond-> []
                      (and (= :excerpt mode) (nil? ex))
                      (conj (result/error :schema/missing-snapshot-excerpt
                                          "Snapshot with mode 'excerpt' requires an excerpt spec (lines or container)"
                                          (conj path :excerpt)))

                      (and (some? ex) (not= :excerpt mode))
                      (conj (result/error :schema/unexpected-snapshot-excerpt
                                          "Snapshot excerpt spec requires mode: excerpt"
                                          (conj path :mode))))
          ex-errs (if (some? ex)
                    (check-snapshot-excerpt (conj path :excerpt) ex)
                    [])]
      (vec (concat path-errs mode-errs ex-errs)))
    []))

(defn- check-store-entry
  [path entry]
  (if (and (map? entry)
           (not= :bare_archive_dir (:kind entry))
           (not= "bare_archive_dir" (:kind entry))
           (not (contains? entry :path))
           (not (contains? entry :url))
           (not (contains? entry :locator)))
    [(result/error :schema/missing-store-locator
                   "Structured store entry requires at least one of path, url, or locator"
                   path)]
    []))

(defn- check-stores-map
  [stores]
  (if (map? stores)
    (mapcat (fn [[ns-k entries]]
              (when (sequential? entries)
                (mapcat (fn [[idx entry]]
                          (check-store-entry [:stores ns-k idx] entry))
                        (map-indexed vector entries))))
            stores)
    []))

(defn- check-entry-invariants
  [path entry {:keys [hashes-mode check-witness-attestation? check-policy? check-snapshot?]}]
  (concat
   (case hashes-mode
     :always-container (check-container-hash-pair path (:container entry) (:hashes entry))
     :container (when (contains? entry :hashes)
                  (check-container-hash-pair path (:container entry) (:hashes entry)))
     :overlay (when (contains? entry :hashes)
                (check-overlay-hash-pair path (:container entry) (:hashes entry)))
     nil)
   (when (contains? entry :container)
     (check-css-container (conj path :container) (:container entry)))
   (when (contains? entry :output_scope)
     (check-output-scope (conj path :output_scope) (:output_scope entry)))
   (when (and check-snapshot? (contains? entry :snapshot))
     (check-snapshot-descriptor (conj path :snapshot) (:snapshot entry)))
   (when (and check-witness-attestation? (contains? entry :witness))
     (check-witness (conj path :witness) (:witness entry)))
   (when (and check-policy? (contains? entry :check_policy))
     (check-policy-selectors (conj path :check_policy) (:check_policy entry)))))

(defn- check-indexed-entries
  [base-path entries opts]
  (mapcat (fn [[idx entry]]
            (check-entry-invariants (conj base-path idx) entry opts))
          (map-indexed vector entries)))

(defn- check-ir-nodes-invariants
  [nodes path]
  (into []
        (mapcat (fn [[idx node]]
                  (let [n-path (conj path idx)]
                    (concat
                     (check-indexed-entries (conj n-path :citations) (:citations node) {:check-policy? true})
                     (when (vector? (:children node))
                       (check-ir-nodes-invariants (:children node) (conj n-path :children)))))))
        (map-indexed vector nodes)))

(defn- check-watch-document
  [doc]
  (let [entries (if (sequential? (:watch doc)) (:watch doc) [])]
    (first
     (reduce
      (fn [[errs seen] [idx entry]]
        (let [wid (:id entry)]
          (if (and (string? wid) (contains? seen wid))
            [(conj errs (result/error :schema/duplicate-watch-id
                                      (str "Duplicate watch entry id: " wid)
                                      [:watch idx :id]))
             seen]
            [errs (cond-> seen (string? wid) (conj wid))])))
      [[] #{}]
      (map-indexed vector entries)))))

(defn- check-view-model
  [vm]
  (let [cards (if (map? (:pin_cite_cards vm)) (:pin_cite_cards vm) {})
        card-errs
        (into []
              (mapcat (fn [[card-key card]]
                        (concat
                         (when (and (map? card)
                                    (some? (:pin_cite_id card))
                                    (not= card-key (:pin_cite_id card)))
                           [(result/error :schema/pin-cite-id-mismatch
                                          (str "pin_cite_cards key " card-key
                                               " does not match pin_cite_id " (:pin_cite_id card))
                                          [:pin_cite_cards card-key :pin_cite_id])])
                         (when (and (map? card) (contains? card :hashes))
                           (check-hash-co-presence [:pin_cite_cards card-key :hashes] (:hashes card)))
                         (when (and (map? card) (contains? card :container))
                           (check-css-container [:pin_cite_cards card-key :container] (:container card))))))
              cards)
        dangling-errs
        (into []
              (mapcat (fn [[idx item]]
                        (keep-indexed (fn [pi pid]
                                        (when-not (contains? cards pid)
                                          (result/error :schema/dangling-pin-cite-id
                                                        (str "Item " (:id item)
                                                             " references unknown pin_cite_id: " pid)
                                                        [:items idx :pin_cite_ids pi])))
                                      (:pin_cite_ids item))))
              (map-indexed vector (:items vm)))]
    (into card-errs dangling-errs)))

(defn invariant-errors
  "Returns a vector of structured `citena.result` error maps for any
  cross-field invariant violations on `value` under `schema-key`."
  [schema-key value]
  (case schema-key
    :citena/AnchorHashes
    (check-hash-co-presence [] value)

    (:citena/CheckPolicy :citena/SourceProfile)
    (check-policy-selectors [] value)

    (:citena/ColumnsOutputScope :citena/OutputScope)
    (check-output-scope [] value)

    (:citena/CiSignedAttestation :citena/Attestation)
    (check-attestation [] value)

    (:citena/DiscussionWitness :citena/ChangeRequestWitness
                               :citena/LocalCliWitness :citena/CiRunWitness
                               :citena/ExperimentWitness :citena/Witness)
    (check-witness [] value)

    (:citena/CssSelector :citena/Container)
    (check-css-container [] value)

    :citena/Anchor
    (vec (concat (when (and (not (contains? value :span))
                            (not (contains? value :output_scope))
                            (nil? (get-in value [:container :refinedBy])))
                   [(result/error :schema/missing-span
                                  "Anchor must specify :span, :container.refinedBy, or :output_scope"
                                  [:span])])
                 (check-entry-invariants [] value {:hashes-mode :always-container})))

    :citena/SnapshotExcerpt
    (vec (check-snapshot-excerpt [] value))

    :citena/SnapshotDescriptor
    (vec (check-snapshot-descriptor [] value))

    :citena/SourceEntry
    (vec (check-entry-invariants [] value {:hashes-mode :container
                                           :check-witness-attestation? true
                                           :check-policy? true
                                           :check-snapshot? true}))

    :citena/SourcesCatalog
    (vec (concat
          (mapcat (fn [[profile-id profile]]
                    (check-policy-selectors [:profiles profile-id] profile))
                  (:profiles value))
          (mapcat (fn [[source-id entry]]
                    (check-entry-invariants [:sources source-id] entry
                                            {:hashes-mode :container
                                             :check-witness-attestation? true
                                             :check-policy? true
                                             :check-snapshot? true}))
                  (:sources value))))

    (:citena/Citation :citena/IrCitation)
    (vec (check-entry-invariants [] value {:hashes-mode :overlay
                                           :check-policy? true}))

    :citena/CitationsManifest
    (vec (check-indexed-entries [:citations] (:citations value) {:hashes-mode :overlay
                                                                 :check-policy? true}))

    :citena/StructuredStoreEntry
    (vec (check-store-entry [] value))

    :citena/StoreEntry
    (vec (check-store-entry [] value))

    :citena/Config
    (vec (check-stores-map (:stores value)))

    :citena/WatchDocument
    (check-watch-document value)

    :citena/IrDocument
    (vec (concat (check-indexed-entries [:citations] (:citations value) {:check-policy? true})
                 (check-ir-nodes-invariants (:nodes value) [:nodes])))

    :citena/ViewModel
    (check-view-model value)

    []))
