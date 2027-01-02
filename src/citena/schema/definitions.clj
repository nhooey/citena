(ns citena.schema.definitions
  "Authoritative closed Malli schema definitions and programmatic IR node
  extension helpers backing `citena.schema`."
  (:require
   [citena.schema.harness-specs :as harness-specs]
   [citena.schema.primitives :as prim]))

(def ^:private policy-entries
  [[:outer_churn {:optional true} [:ref :citena/OuterChurnPolicy]]
   [:html_exclude {:optional true} [:vector prim/non-empty-string]]
   [:html_exclude_extra {:optional true} [:vector prim/non-empty-string]]
   [:ignore_spans {:optional true} [:vector {:min 1} [:ref :citena/IgnoreSpan]]]
   [:normalizer {:optional true} [:ref :citena/NormalizerId]]])

(def ^:private span-common-entries
  [[:match_mode [:ref :citena/MatchMode]]
   [:prefix {:optional true} :string]
   [:suffix {:optional true} :string]
   [:occurrence {:optional true} prim/positive-int]])

(def ^:private anchor-overlay-entries
  [[:path {:optional true} prim/non-empty-string]
   [:output_scope {:optional true} [:ref :citena/OutputScope]]
   [:container {:optional true} [:ref :citena/Container]]
   [:span {:optional true} [:ref :citena/SpanSelector]]])

(def ^:private citation-head-entries
  (into [[:source_id prim/non-empty-string]
         [:mode [:ref :citena/Mode]]
         [:verification_status {:optional true} [:ref :citena/VerificationStatus]]]
        (concat anchor-overlay-entries
                [[:hashes {:optional true} [:ref :citena/AnchorHashes]]
                 [:check_policy {:optional true} [:ref :citena/CheckPolicy]]])))

(def ^:private citation-tail-entries
  [[:origin {:optional true} [:ref :citena/Origin]]
   [:disposition {:optional true} [:ref :citena/Disposition]]
   [:reasons {:optional true} [:ref :citena/Reasons]]
   [:traces_to {:optional true} [:vector [:ref :citena/TraceTarget]]]
   [:release_range {:optional true} [:ref :citena/ReleaseRange]]
   [:notes {:optional true} :string]])

(def witness-metadata-entries
  "Shared optional metadata entries present on every witness schema."
  [[:work_id {:optional true} prim/non-empty-string]
   [:provider {:optional true} prim/non-empty-string]
   [:presentation_url {:optional true} prim/non-empty-string]
   [:title {:optional true} prim/non-empty-string]
   [:authors {:optional true} [:vector prim/non-empty-string]]
   [:visibility {:optional true} prim/visibility-schema]
   [:private {:optional true} :boolean]
   [:copyrighted {:optional true} :boolean]
   [:license {:optional true} prim/non-empty-string]
   [:notes {:optional true} :string]])

(def witness-kinds
  "Ordered built-in domain witness kinds."
  prim/witness-kind-values)

(def witness-schema-names
  "Maps each built-in witness kind to its canonical schema suffix."
  {:vcs_file "VcsFileWitness"
   :discussion "DiscussionWitness"
   :change_request "ChangeRequestWitness"
   :ci_run "CiRunWitness"
   :web_doc "WebDocWitness"
   :local_file "LocalFileWitness"
   :local_cli "LocalCliWitness"
   :experiment "ExperimentWitness"
   :bibliographic "BibliographicWitness"
   :external "ExternalWitness"})

(def witness-field-specs
  "Map `{kind [malli-map-entries...]}` for all built-in domain witness kinds."
  {:vcs_file [[:rev [:ref :citena/VcsRev]]
              [:path prim/non-empty-string]
              [:vcs {:optional true} prim/non-empty-string]
              [:repo {:optional true} prim/non-empty-string]
              [:remotes {:optional true} [:vector prim/non-empty-string]]
              [:blob_sha {:optional true} prim/non-empty-string]
              [:track_ref {:optional true} prim/non-empty-string]
              [:locators {:optional true} [:vector prim/non-empty-string]]
              [:version_date {:optional true} [:ref :citena/Iso8601]]]
   :discussion [[:message_id {:optional true} prim/non-empty-string]
                [:thread_uri {:optional true} prim/non-empty-string]
                [:repo {:optional true} prim/non-empty-string]
                [:number {:optional true} prim/positive-int]
                [:comment_id {:optional true} [:or prim/positive-int prim/non-empty-string]]
                [:locators {:optional true} [:vector prim/non-empty-string]]
                [:version_date {:optional true} [:ref :citena/Iso8601]]]
   :change_request [[:change_id {:optional true} prim/non-empty-string]
                    [:thread_uri {:optional true} prim/non-empty-string]
                    [:repo {:optional true} prim/non-empty-string]
                    [:number {:optional true} prim/positive-int]
                    [:comment_id {:optional true} [:or prim/positive-int prim/non-empty-string]]
                    [:head_rev {:optional true} [:ref :citena/VcsRev]]
                    [:base_rev {:optional true} [:ref :citena/VcsRev]]
                    [:locators {:optional true} [:vector prim/non-empty-string]]
                    [:version_date {:optional true} [:ref :citena/Iso8601]]]
   :ci_run [[:run_id [:or prim/positive-int prim/non-empty-string]]
            [:repo {:optional true} prim/non-empty-string]
            [:workflow {:optional true} prim/non-empty-string]
            [:commit {:optional true} [:ref :citena/VcsRev]]
            [:job_name {:optional true} prim/non-empty-string]
            [:locators {:optional true} [:vector prim/non-empty-string]]
            [:observed_at {:optional true} [:ref :citena/Iso8601]]
            [:version_date {:optional true} [:ref :citena/Iso8601]]
            [:attestation {:optional true} [:ref :citena/Attestation]]
            [:code_ref {:optional true} [:ref :citena/CodeRef]]]
   :web_doc [[:url {:optional true} prim/non-empty-string]
             [:locators {:optional true} [:vector prim/non-empty-string]]
             [:version_url {:optional true} prim/non-empty-string]
             [:version_date {:optional true} [:ref :citena/Iso8601]]]
   :local_file [[:path prim/non-empty-string]]
   :local_cli [[:command [:vector {:min 1} prim/non-empty-string]]
               [:tool {:optional true} prim/non-empty-string]
               [:version {:optional true} prim/non-empty-string]
               [:observed_at {:optional true} [:ref :citena/Iso8601]]
               [:exit_code {:optional true} :int]
               [:stderr_sha256 {:optional true} [:ref :citena/Sha256]]
               [:attestation {:optional true} [:ref :citena/Attestation]]
               [:code_ref {:optional true} [:ref :citena/CodeRef]]]
   :experiment [[:experiment_id prim/non-empty-string]
                [:observed_at [:ref :citena/Iso8601]]
                [:command {:optional true} [:vector {:min 1} prim/non-empty-string]]
                [:protocol {:optional true} prim/non-empty-string]
                [:harness {:optional true} [:ref :citena/HarnessRef]]
                [:model {:optional true} prim/non-empty-string]
                [:artifact_hashes {:optional true} [:map-of prim/non-empty-string [:ref :citena/Sha256]]]
                [:details {:optional true} [:map]]
                [:attestation {:optional true} [:ref :citena/Attestation]]
                [:code_ref {:optional true} [:ref :citena/CodeRef]]]
   :bibliographic [[:publisher {:optional true} prim/non-empty-string]
                   [:venue {:optional true} prim/non-empty-string]
                   [:edition {:optional true} prim/non-empty-string]
                   [:year {:optional true} :int]
                   [:isbn {:optional true} prim/non-empty-string]
                   [:doi {:optional true} prim/non-empty-string]
                   [:url {:optional true} prim/non-empty-string]
                   [:version_url {:optional true} prim/non-empty-string]
                   [:locators {:optional true} [:vector prim/non-empty-string]]
                   [:pages {:optional true} prim/non-empty-string]
                   [:version_date {:optional true} [:ref :citena/Iso8601]]]
   :external [[:provider prim/non-empty-string]
              [:id prim/non-empty-string]
              [:fields {:optional true} [:map]]
              [:locators {:optional true} [:vector prim/non-empty-string]]
              [:version_date {:optional true} [:ref :citena/Iso8601]]]})

(defn- closed-witness
  [kind fields common-entries]
  (let [declared-keys (into #{} (map first) fields)
        filtered-common (remove #(contains? declared-keys (first %)) common-entries)]
    (into [:map {:closed true}
           [:witness_id {:optional true} prim/non-empty-string]
           [:kind [:= kind]]]
          (concat fields filtered-common))))

(defn build-witness-schemas
  "Builds closed Malli schemas for all built-in domain witness kinds plus a
  `:multi {:dispatch :kind}` union schema under `:witness-ref`.

  Downstream consumers can extend citena's witness union without copy-pasting
  the core `*Witness` schemas by passing:
  - `:witness-ref` — registry keyword for the union schema (default `:citena/Witness`).
  - `:ns` — namespace string for the generated `*Witness` registry keys
    (defaults to `(namespace witness-ref)` or `\"citena\"`).
  - `:extra-common-entries` — optional Malli `:map` entries appended to every
    built-in witness schema.
  - `:extra-kind-entries` — optional `{kind-kw [entries...]}` map appended to
    specific built-in witness kinds.
  - `:extra-branches` — optional sequence of `[dispatch-kw schema-form]` pairs
    appended to the `:multi` union."
  ([]
   (build-witness-schemas {}))
  ([{:keys [ns witness-ref extra-common-entries extra-kind-entries extra-branches]
     :or {witness-ref :citena/Witness}}]
   (let [schema-ns (or ns (namespace witness-ref) "citena")
         common (into witness-metadata-entries extra-common-entries)
         witness-defs (into {}
                            (map (fn [kind]
                                   (let [k (keyword schema-ns (get witness-schema-names kind))
                                         fields (concat (get witness-field-specs kind)
                                                        (get extra-kind-entries kind))]
                                     [k (closed-witness kind fields common)])))
                            witness-kinds)
         core-branches (mapv (fn [kind]
                               [kind [:ref (keyword schema-ns (get witness-schema-names kind))]])
                             witness-kinds)
         multi-schema (into [:multi {:dispatch :kind}]
                            (concat core-branches extra-branches))]
     (assoc witness-defs witness-ref multi-schema))))

(defn- indexed-container
  ([kind]
   (indexed-container kind nil))
  ([kind extra-entries]
   (into [:map {:closed true}
          [:kind [:= kind]]
          [:heading_path {:optional true} [:vector prim/non-empty-string]]]
         (concat extra-entries
                 [[:index prim/non-negative-int]
                  [:occurrence {:optional true} prim/positive-int]]))))

(defn- count-map
  [ks]
  (into [:map {:closed true}]
        (map (fn [k] [k prim/non-negative-int]))
        ks))

(def ir-common-node-entries
  "Shared Malli `:map` entry vectors present on every IR node schema."
  [[:id prim/non-empty-string]
   [:title {:optional true} prim/non-empty-string]
   [:disposition {:optional true} [:ref :citena/Disposition]]
   [:reasons {:optional true} [:ref :citena/Reasons]]
   [:citations {:optional true} [:vector [:ref :citena/IrCitation]]]
   [:traces_to {:optional true} [:vector [:ref :citena/TraceTarget]]]
   [:origin {:optional true} [:ref :citena/Origin]]
   [:verification_status {:optional true} [:ref :citena/VerificationStatus]]
   [:rejected_alternatives {:optional true} [:vector [:ref :citena/RejectedAlternative]]]
   [:witness_ids {:optional true} [:vector prim/non-empty-string]]
   [:tags {:optional true} [:vector prim/non-empty-string]]
   [:extensions {:optional true} [:map]]])

(def ir-node-kinds
  "Ordered built-in IR node kinds."
  [:section :prose :excerpt :observation :bibliographic :combine])

(def ir-node-schema-names
  "Maps each built-in IR node kind to its canonical schema suffix."
  {:section "IrSectionNode"
   :prose "IrProseNode"
   :excerpt "IrExcerptNode"
   :observation "IrObservationNode"
   :bibliographic "IrBibliographicNode"
   :combine "IrCombineNode"})

(defn ir-node-field-specs
  "Returns a map `{kind [malli-map-entries...]}` for all 6 built-in IR node
  kinds, parameterizing recursive `:children` vectors by `child-node-ref`
  (default `:citena/IrNode`)."
  ([]
   (ir-node-field-specs :citena/IrNode))
  ([child-node-ref]
   (let [children-entry [:children [:vector [:ref child-node-ref]]]
         level-entry [:level {:optional true} [:int {:min 1 :max 6}]]
         slots-entry [:slots {:optional true} [:vector prim/non-empty-string]]]
     {:section [level-entry
                [:body {:optional true} :string]
                slots-entry
                children-entry]
      :prose [level-entry
              [:body :string]
              slots-entry]
      :excerpt [[:source_id {:optional true} prim/non-empty-string]
                [:citation_id {:optional true} prim/non-empty-string]
                [:quote {:optional true} :string]
                [:body {:optional true} :string]
                slots-entry]
      :observation [[:ledger_id {:optional true} prim/non-empty-string]
                    [:entry_id {:optional true} prim/non-empty-string]
                    [:subject {:optional true} prim/non-empty-string]
                    [:body {:optional true} :string]
                    slots-entry
                    [:details {:optional true} [:map]]]
      :bibliographic [[:work_id {:optional true} prim/non-empty-string]
                      [:witness_id {:optional true} prim/non-empty-string]
                      [:body {:optional true} :string]
                      slots-entry]
      :combine [level-entry
                [:separator {:optional true} :string]
                [:body {:optional true} :string]
                slots-entry
                children-entry]})))

(defn build-ir-node-schemas
  "Builds closed Malli schemas for all 6 built-in IR node kinds plus a
  `:multi {:dispatch :kind}` union schema under `:node-ref`.

  Downstream consumers can extend citena's IR without copy-pasting the 6 core
  `Ir*Node` schemas by passing:
  - `:node-ref` — registry keyword for the union schema and `:children`
    recursive references (default `:citena/IrNode`).
  - `:ns` — namespace string for the generated `Ir*Node` registry keys
    (defaults to `(namespace node-ref)` or `\"citena\"`).
  - `:extra-common-entries` — optional Malli `:map` entries appended to every
    built-in IR node schema.
  - `:extra-kind-entries` — optional `{kind-kw [entries...]}` map appended to
    specific built-in IR node kinds.
  - `:extra-branches` — optional sequence of `[dispatch-kw schema-form]` pairs
    appended to the `:multi` union."
  ([]
   (build-ir-node-schemas {}))
  ([{:keys [ns node-ref extra-common-entries extra-kind-entries extra-branches]
     :or {node-ref :citena/IrNode}}]
   (let [schema-ns (or ns (namespace node-ref) "citena")
         field-specs (ir-node-field-specs node-ref)
         common (into ir-common-node-entries extra-common-entries)
         node-defs (into {}
                         (map (fn [kind]
                                (let [k (keyword schema-ns (get ir-node-schema-names kind))
                                      fields (concat (get field-specs kind)
                                                     (get extra-kind-entries kind))]
                                  [k (into [:map {:closed true}
                                            [:kind [:= kind]]]
                                           (concat common fields))])))
                         ir-node-kinds)
         core-branches (mapv (fn [kind]
                               [kind [:ref (keyword schema-ns (get ir-node-schema-names kind))]])
                             ir-node-kinds)
         multi-schema (into [:multi {:dispatch :kind}]
                            (concat core-branches extra-branches))]
     (assoc node-defs node-ref multi-schema))))

(def core-definitions
  "Authoritative immutable map of core citena Malli schema definitions."
  (merge
   {:citena/NonEmptyString prim/non-empty-string
    :citena/Sha256 prim/sha256-digest
    :citena/VcsRev prim/vcs-rev
    :citena/Iso8601 prim/iso8601-string
    :citena/HarnessId (into [:enum] harness-specs/canonical-harness-ids)
    :citena/HarnessDiscoveryArtifactClass (into [:enum] harness-specs/canonical-discovery-artifact-classes)
    :citena/HarnessDiscoveryScope (into [:enum] harness-specs/canonical-discovery-scopes)
    :citena/HarnessLifecycleEvent (into [:enum] harness-specs/canonical-lifecycle-events)
    :citena/HarnessLifecycleCapability (into [:enum] harness-specs/canonical-lifecycle-capabilities)
    :citena/HarnessHookMode (into [:enum] harness-specs/canonical-hook-modes)
    :citena/HarnessObservabilitySignal (into [:enum] harness-specs/canonical-observability-signals)

    :citena/HarnessMetadata
    [:map {:closed true}
     [:id [:ref :citena/HarnessId]]
     [:version {:optional true} prim/non-empty-string]
     [:discovery_scopes {:optional true} [:vector {:min 1} [:ref :citena/HarnessDiscoveryScope]]]
     [:discovery_artifacts {:optional true} [:vector {:min 1} [:ref :citena/HarnessDiscoveryArtifactClass]]]
     [:root_env_override {:optional true} prim/non-empty-string]
     [:lifecycle_events {:optional true} [:vector {:min 1} [:ref :citena/HarnessLifecycleEvent]]]
     [:lifecycle_capabilities {:optional true} [:vector {:min 1} [:ref :citena/HarnessLifecycleCapability]]]
     [:hook_mode {:optional true} [:ref :citena/HarnessHookMode]]
     [:observability_signals {:optional true} [:vector {:min 1} [:ref :citena/HarnessObservabilitySignal]]]]

    :citena/HarnessRef
    [:or
     [:ref :citena/HarnessId]
     [:ref :citena/HarnessMetadata]]

    :citena/NormalizerId prim/normalizer-id-schema
    :citena/MediaType prim/media-type-schema
    :citena/NormalizerEnvelopeKind (prim/keyword-enum prim/normalizer-envelope-kind-values)

    :citena/NormalizerConfig
    [:map {:closed true}
     [:css_exclude {:optional true} [:vector prim/non-empty-string]]
     [:css_selector {:optional true} prim/non-empty-string]
     [:output_scope {:optional true} [:ref :citena/OutputScope]]
     [:url {:optional true} prim/non-empty-string]
     [:max_file_bytes {:optional true} prim/positive-int]
     [:max_ast_nodes {:optional true} prim/positive-int]]

    :citena/NormalizerRequest
    [:map {:closed true}
     [:protocol_version [:= 1]]
     [:normalizer_id {:optional true} [:ref :citena/NormalizerId]]
     [:media_type [:ref :citena/MediaType]]
     [:raw_utf8 {:optional true} :string]
     [:raw_bytes_base64 {:optional true} :string]
     [:config {:optional true} [:ref :citena/NormalizerConfig]]]

    :citena/NormalizerEnvelope
    [:map {:closed true}
     [:kind [:ref :citena/NormalizerEnvelopeKind]]
     [:selector [:map]]
     [:text :string]
     [:exact_sha256 [:ref :citena/Sha256]]
     [:norm_sha256 [:ref :citena/Sha256]]
     [:byte_start {:optional true} prim/non-negative-int]
     [:byte_end {:optional true} prim/non-negative-int]]

    :citena/NormalizerMetadata
    [:map {:closed true}
     [:title {:optional true} prim/non-empty-string]
     [:authors {:optional true} [:vector prim/non-empty-string]]
     [:version_url {:optional true} prim/non-empty-string]
     [:version_date {:optional true} [:ref :citena/Iso8601]]
     [:normalizer_id [:ref :citena/NormalizerId]]
     [:normalizer_version prim/non-empty-string]
     [:quality_score {:optional true} [:or [:double {:min 0.0 :max 1.0}] [:int {:min 0 :max 1}]]]]

    :citena/NormalizerOutput
    [:map {:closed true}
     [:canonical_text :string]
     [:envelopes [:vector [:ref :citena/NormalizerEnvelope]]]
     [:doc_hash [:ref :citena/Sha256]]
     [:metadata [:ref :citena/NormalizerMetadata]]]
    :citena/Audience [:enum :maintainer :agent]
    :citena/Mode [:enum :transclude :cite :diverge :absence]
    :citena/Disposition [:enum :included :omitted :rejected :superseded]
    :citena/VerificationStatus [:enum :verified :partial :unverified :unsupported]
    :citena/Origin (prim/keyword-enum prim/origin-values)
    :citena/EdgeRelation (prim/keyword-enum prim/edge-relation-values)

    :citena/EdgeWarrant
    [:map {:closed true}
     [:kind prim/non-empty-string]
     [:summary {:optional true} prim/non-empty-string]
     [:verifier {:optional true} prim/non-empty-string]
     [:artifact_sha256 {:optional true} [:ref :citena/Sha256]]
     [:details {:optional true} [:map]]]

    :citena/TraceTargetEdge
    [:map {:closed true}
     [:to prim/non-empty-string]
     [:relation {:optional true} [:ref :citena/EdgeRelation]]
     [:warrant {:optional true} [:ref :citena/EdgeWarrant]]]

    :citena/TraceTarget
    [:or
     prim/non-empty-string
     [:ref :citena/TraceTargetEdge]]
    :citena/MatchMode (prim/keyword-enum prim/match-mode-values)
    :citena/Outcome [:enum :confirmed :changed :inconclusive]
    :citena/Visibility prim/visibility-schema
    :citena/OuterChurnPolicy (prim/keyword-enum prim/outer-churn-policy-values)

    :citena/IgnoreSpan prim/ignore-span-schema

    :citena/CheckPolicy
    (into [:map {:closed true}] policy-entries)

    :citena/SourceProfile
    (into [:map {:closed true}
           [:extends {:optional true} prim/non-empty-string]]
          policy-entries)

    :citena/Reason
    [:map {:closed true}
     [:audience [:ref :citena/Audience]]
     [:text prim/non-empty-string]]

    :citena/Reasons
    [:vector [:ref :citena/Reason]]

    :citena/ReleaseRange
    [:map {:closed true}
     [:since {:optional true} prim/non-empty-string]
     [:changed_in {:optional true} prim/non-empty-string]
     [:differs_in {:optional true} prim/non-empty-string]
     [:fails_in {:optional true} prim/non-empty-string]]

    :citena/RejectedAlternative
    [:map {:closed true}
     [:option prim/non-empty-string]
     [:reasons [:ref :citena/Reasons]]
     [:witness_ids {:optional true} [:vector prim/non-empty-string]]]

    :citena/Work
    [:map {:closed true}
     [:work_id prim/non-empty-string]
     [:title prim/non-empty-string]
     [:authors {:optional true} [:vector prim/non-empty-string]]
     [:publisher {:optional true} prim/non-empty-string]
     [:year {:optional true} :int]
     [:identifiers {:optional true} [:map-of prim/non-empty-string prim/non-empty-string]]
     [:url {:optional true} prim/non-empty-string]
     [:notes {:optional true} :string]]

    :citena/AttestationTier (prim/keyword-enum prim/attestation-tier-values)

    :citena/CiSignedAttestation
    [:map {:closed true}
     [:tier [:= :ci_signed]]
     [:run_url prim/non-empty-string]
     [:workflow prim/non-empty-string]
     [:commit [:ref :citena/VcsRev]]
     [:oidc_issuer {:optional true} prim/non-empty-string]
     [:slsa_provenance_sha256 {:optional true} [:ref :citena/Sha256]]
     [:artifact_sha256 {:optional true} [:ref :citena/Sha256]]
     [:job_name {:optional true} prim/non-empty-string]
     [:observed_at {:optional true} [:ref :citena/Iso8601]]]

    :citena/CiLoggedAttestation
    [:map {:closed true}
     [:tier [:= :ci_logged]]
     [:run_url prim/non-empty-string]
     [:workflow prim/non-empty-string]
     [:commit [:ref :citena/VcsRev]]
     [:job_name {:optional true} prim/non-empty-string]
     [:observed_at {:optional true} [:ref :citena/Iso8601]]]

    :citena/LocalReproducibleAttestation
    [:map {:closed true}
     [:tier [:= :local_reproducible]]
     [:repo prim/non-empty-string]
     [:rev [:ref :citena/VcsRev]]
     [:env_lock_sha256 [:ref :citena/Sha256]]
     [:command [:vector {:min 1} prim/non-empty-string]]
     [:stdout_sha256 [:ref :citena/Sha256]]
     [:stderr_sha256 {:optional true} [:ref :citena/Sha256]]
     [:observed_at {:optional true} [:ref :citena/Iso8601]]]

    :citena/LocalClaimedAttestation
    [:map {:closed true}
     [:tier [:= :local_claimed]]
     [:observed_at [:ref :citena/Iso8601]]
     [:command {:optional true} [:vector {:min 1} prim/non-empty-string]]
     [:host_note {:optional true} prim/non-empty-string]]

    :citena/Attestation
    [:multi {:dispatch :tier}
     [:ci_signed [:ref :citena/CiSignedAttestation]]
     [:ci_logged [:ref :citena/CiLoggedAttestation]]
     [:local_reproducible [:ref :citena/LocalReproducibleAttestation]]
     [:local_claimed [:ref :citena/LocalClaimedAttestation]]]

    :citena/CodeRef
    [:map {:closed true}
     [:source_id prim/non-empty-string]
     [:rev {:optional true} [:ref :citena/VcsRev]]
     [:path {:optional true} prim/non-empty-string]
     [:hashes {:optional true} [:ref :citena/AnchorHashes]]]

    :citena/CodeRefStatus
    [:map {:closed true}
     [:source_id prim/non-empty-string]
     [:status [:enum :fresh :stale :missing]]
     [:reason [:enum :unchanged :rev_mismatch :hash_mismatch :source_drifted :missing_source :missing_file]]
     [:pinned_rev {:optional true} [:ref :citena/VcsRev]]
     [:observed_rev {:optional true} [:ref :citena/VcsRev]]
     [:pinned_file_sha256 {:optional true} [:ref :citena/Sha256]]
     [:observed_file_sha256 {:optional true} [:ref :citena/Sha256]]
     [:message {:optional true} :string]]

    :citena/ProviderFormat (prim/keyword-enum prim/provider-format-values)

    :citena/ThreadComment
    [:map {:closed true}
     [:id [:or prim/positive-int prim/non-empty-string]]
     [:author prim/non-empty-string]
     [:created_at [:ref :citena/Iso8601]]
     [:body :string]]

    :citena/ThreadSnapshot
    [:map {:closed true}
     [:state prim/non-empty-string]
     [:state_reason {:optional true} [:maybe prim/non-empty-string]]
     [:labels {:optional true} [:vector prim/non-empty-string]]
     [:draft {:optional true} :boolean]
     [:merged_at {:optional true} [:maybe [:ref :citena/Iso8601]]]
     [:body :string]
     [:comments [:vector [:ref :citena/ThreadComment]]]]

    :citena/ProviderProjection
    (prim/build-provider-projection-schema
     {:kind (prim/keyword-enum prim/provider-projection-kind-values)
      :provider-format [:ref :citena/ProviderFormat]})

    :citena/ProviderDescriptor
    (prim/build-provider-descriptor-schema
     {:witness-kind prim/witness-kind-enum
      :provider-format [:ref :citena/ProviderFormat]
      :projection [:ref :citena/ProviderProjection]
      :required-base? true})

    :citena/RouteLayer (prim/keyword-enum prim/route-layer-values)
    :citena/RouteScheme (prim/keyword-enum prim/route-scheme-values)

    :citena/RouteRule
    (prim/build-route-rule-schema
     {:map-key prim/non-empty-string
      :scheme [:ref :citena/RouteScheme]
      :witness-kind prim/witness-kind-enum
      :layer [:ref :citena/RouteLayer]})

    :citena/RouteTable
    [:map {:closed true}
     [:schema_version {:optional true} [:= 1]]
     [:routes [:map-of prim/non-empty-string [:ref :citena/RouteRule]]]]

    :citena/ColumnsOutputScope
    [:map {:closed true}
     [:kind [:= :columns]]
     [:delimiter [:or [:= :whitespace] [:string {:min 1 :max 1}]]]
     [:columns [:vector {:min 1} [:or prim/positive-int prim/non-empty-string]]]
     [:header_row {:optional true} [:or :boolean prim/positive-int]]
     [:key_column {:optional true} [:or prim/positive-int prim/non-empty-string]]
     [:row_key {:optional true} prim/non-empty-string]
     [:join {:optional true} [:enum :space :tab]]]

    :citena/BorderSectionOutputScope
    [:map {:closed true}
     [:kind [:= :border_section]]
     [:start prim/non-empty-string]
     [:end prim/non-empty-string]
     [:prefix {:optional true} :string]
     [:suffix {:optional true} :string]
     [:occurrence {:optional true} prim/positive-int]]

    :citena/OutputScope
    [:multi {:dispatch :kind}
     [:columns [:ref :citena/ColumnsOutputScope]]
     [:border_section [:ref :citena/BorderSectionOutputScope]]]

    :citena/HeadingSectionContainer
    [:map {:closed true}
     [:kind [:= :heading_section]]
     [:heading_path [:vector {:min 1} prim/non-empty-string]]
     [:occurrence {:optional true} prim/positive-int]]

    :citena/ParagraphContainer (indexed-container :paragraph)
    :citena/ListItemContainer (indexed-container :list_item)
    :citena/BlockquoteContainer (indexed-container :blockquote)
    :citena/FencedCodeContainer (indexed-container :fenced_code [[:lang {:optional true} :string]])
    :citena/TableContainer (indexed-container :table)

    :citena/CssSelector
    [:map {:closed true}
     [:kind [:= :css]]
     [:type {:optional true} [:= "CssSelector"]]
     [:value prim/non-empty-string]
     [:exclude {:optional true} [:vector {:min 1} prim/non-empty-string]]
     [:inherit_exclude {:optional true} :boolean]
     [:occurrence {:optional true} prim/positive-int]
     [:refinedBy {:optional true} [:ref :citena/SpanSelector]]]

    :citena/JsonPointerContainer
    [:map {:closed true}
     [:kind [:= :json_pointer]]
     [:pointer prim/rfc6901-pointer-schema]]

    :citena/Container
    [:multi {:dispatch :kind}
     [:heading_section [:ref :citena/HeadingSectionContainer]]
     [:paragraph [:ref :citena/ParagraphContainer]]
     [:list_item [:ref :citena/ListItemContainer]]
     [:blockquote [:ref :citena/BlockquoteContainer]]
     [:fenced_code [:ref :citena/FencedCodeContainer]]
     [:table [:ref :citena/TableContainer]]
     [:css [:ref :citena/CssSelector]]
     [:json_pointer [:ref :citena/JsonPointerContainer]]]

    :citena/TextQuoteBound
    [:map {:closed true}
     [:type {:optional true} [:= "TextQuoteSelector"]]
     [:exact prim/non-empty-string]
     [:prefix {:optional true} :string]
     [:suffix {:optional true} :string]]

    :citena/TextQuoteSelector
    (into [:map {:closed true}
           [:type {:optional true} [:= "TextQuoteSelector"]]
           [:exact prim/non-empty-string]]
          span-common-entries)

    :citena/RangeSelector
    (into [:map {:closed true}
           [:type {:optional true} [:= "RangeSelector"]]
           [:startSelector [:ref :citena/TextQuoteBound]]
           [:endSelector [:ref :citena/TextQuoteBound]]]
          span-common-entries)

    :citena/SpanSelector
    [:or
     [:ref :citena/TextQuoteSelector]
     [:ref :citena/RangeSelector]]

    :citena/AnchorHashes
    [:map {:closed true}
     [:file_sha256 [:ref :citena/Sha256]]
     [:container_exact_sha256 {:optional true} [:ref :citena/Sha256]]
     [:container_norm_sha256 {:optional true} [:ref :citena/Sha256]]
     [:quote_sha256 [:ref :citena/Sha256]]
     [:normalizer {:optional true} [:ref :citena/NormalizerId]]]

    :citena/Anchor
    (into [:map {:closed true}
           [:source_id prim/non-empty-string]]
          (concat anchor-overlay-entries
                  [[:hashes [:ref :citena/AnchorHashes]]]))

    :citena/Citation
    (into [:map {:closed true}]
          (concat citation-head-entries citation-tail-entries))

    :citena/CitationsManifest
    [:map {:closed true}
     [:schema_version [:= 1]]
     [:citations [:vector [:ref :citena/Citation]]]
     [:origin {:optional true} [:ref :citena/Origin]]
     [:disposition {:optional true} [:ref :citena/Disposition]]
     [:verification_status {:optional true} [:ref :citena/VerificationStatus]]
     [:traces_to {:optional true} [:vector [:ref :citena/TraceTarget]]]
     [:reasons {:optional true} [:ref :citena/Reasons]]
     [:rejected_alternatives {:optional true} [:vector [:ref :citena/RejectedAlternative]]]
     [:release_range {:optional true} [:ref :citena/ReleaseRange]]]

    :citena/SnapshotMode [:enum :verbatim :excerpt]

    :citena/SnapshotExcerpt
    [:map {:closed true}
     [:lines {:optional true} [:tuple prim/positive-int prim/positive-int]]
     [:container {:optional true} [:ref :citena/Container]]]

    :citena/SnapshotDescriptor
    [:map {:closed true}
     [:path {:optional true} prim/snapshot-path-schema]
     [:sha256 [:ref :citena/Sha256]]
     [:mode {:optional true} [:ref :citena/SnapshotMode]]
     [:excerpt {:optional true} [:ref :citena/SnapshotExcerpt]]
     [:upstream_sha256 {:optional true} [:ref :citena/Sha256]]
     [:normalizer {:optional true} [:ref :citena/NormalizerId]]]

    :citena/SourceEntry
    (into [:map {:closed true}
           [:witness [:ref :citena/Witness]]]
          (concat anchor-overlay-entries
                  [[:hashes {:optional true} [:ref :citena/AnchorHashes]]
                   [:snapshot {:optional true} [:ref :citena/SnapshotDescriptor]]
                   [:normalizer {:optional true} [:ref :citena/NormalizerId]]
                   [:profile {:optional true} prim/non-empty-string]
                   [:check_policy {:optional true} [:ref :citena/CheckPolicy]]
                   [:tags {:optional true} [:vector prim/non-empty-string]]
                   [:notes {:optional true} :string]]))

    :citena/SourcesCatalog
    [:map {:closed true}
     [:schema_version [:= 1]]
     [:works {:optional true} [:map-of prim/non-empty-string [:ref :citena/Work]]]
     [:profiles {:optional true} [:map-of prim/non-empty-string [:ref :citena/SourceProfile]]]
     [:sources [:map-of prim/non-empty-string [:ref :citena/SourceEntry]]]]

    :citena/ObservationEntry
    [:map {:closed true}
     [:id {:optional true} prim/non-empty-string]
     [:subject {:optional true} prim/non-empty-string]
     [:observed_at [:ref :citena/Iso8601]]
     [:outcome [:ref :citena/Outcome]]
     [:artifact_hashes [:map-of prim/non-empty-string [:ref :citena/Sha256]]]
     [:max_age_days {:optional true} prim/positive-int]
     [:release_range {:optional true} [:ref :citena/ReleaseRange]]
     [:witness_ids {:optional true} [:vector prim/non-empty-string]]
     [:reasons {:optional true} [:ref :citena/Reasons]]
     [:details {:optional true} [:map]]]

    :citena/DriftStatus (prim/keyword-enum prim/drift-status-values)
    :citena/DriftReason [:enum :unchanged :ambient_edit :outer_churn_suppressed
                         :rewrap_only :semantic_edit
                         :quote_changed :missing_file :missing_container
                         :ambiguous_container :missing_span :ambiguous_span
                         :border_mismatch :source_missing :invalid_anchor
                         :normalizer_mismatch
                         :no_local_snapshot :unanchored_witness :snapshot_mismatch]

    :citena/DriftDiff
    [:map {:closed true}
     [:expected {:optional true} :string]
     [:actual {:optional true} :string]
     [:diff {:optional true} :string]
     [:lines {:optional true} [:vector :string]]
     [:redacted {:optional true} :boolean]]

    :citena/ObservedHashes
    [:map {:closed true}
     [:file_sha256 {:optional true} [:ref :citena/Sha256]]
     [:container_exact_sha256 {:optional true} [:ref :citena/Sha256]]
     [:container_norm_sha256 {:optional true} [:ref :citena/Sha256]]
     [:quote_sha256 {:optional true} [:ref :citena/Sha256]]
     [:normalizer {:optional true} [:ref :citena/NormalizerId]]]

    :citena/DriftWitness
    [:map {:closed true}
     [:witness_id prim/non-empty-string]
     [:kind prim/witness-kind-enum]
     [:provider {:optional true} prim/non-empty-string]
     [:presentation_url {:optional true} prim/non-empty-string]
     [:attestation_tier {:optional true} [:ref :citena/AttestationTier]]
     [:path {:optional true} prim/non-empty-string]
     [:visibility {:optional true} prim/visibility-schema]
     [:private {:optional true} :boolean]
     [:copyrighted {:optional true} :boolean]
     [:redacted {:optional true} :boolean]]

    :citena/EvaluatedTo [:enum :file :container :span :none]

    :citena/DriftStats
    (count-map [:sources_loaded :files_parsed :containers_evaluated
                :short_circuited_file :short_circuited_container
                :full_span_evaluations])

    :citena/DriftItem
    [:map {:closed true}
     [:citation_id {:optional true} prim/non-empty-string]
     [:source_id prim/non-empty-string]
     [:path {:optional true} prim/non-empty-string]
     [:disposition {:optional true} [:ref :citena/Disposition]]
     [:status [:ref :citena/DriftStatus]]
     [:reason [:ref :citena/DriftReason]]
     [:evaluated_to [:ref :citena/EvaluatedTo]]
     [:short_circuited :boolean]
     [:outer_churn_suppressed {:optional true} :boolean]
     [:rewrap_only {:optional true} :boolean]
     [:whole_file {:optional true} :boolean]
     [:failed :boolean]
     [:rejected_alert {:optional true} :boolean]
     [:message {:optional true} :string]
     [:pinned_hashes {:optional true} [:ref :citena/AnchorHashes]]
     [:observed_hashes {:optional true} [:ref :citena/ObservedHashes]]
     [:diff {:optional true} [:ref :citena/DriftDiff]]
     [:witness {:optional true} [:ref :citena/DriftWitness]]
     [:code_ref_status {:optional true} [:ref :citena/CodeRefStatus]]
     [:redacted {:optional true} :boolean]]

    :citena/CustomWatchKind
    [:and
     [:keyword {:json-schema/minLength 1}]
     [:not (prim/keyword-enum prim/watch-kind-values)]]

    :citena/ThreadWatermark
    [:map {:closed true}
     [:state {:optional true} prim/non-empty-string]
     [:labels {:optional true} [:vector prim/non-empty-string]]
     [:draft {:optional true} :boolean]
     [:merged_at {:optional true} [:maybe [:ref :citena/Iso8601]]]
     [:last_comment_id {:optional true} [:maybe [:or prim/positive-int prim/non-empty-string]]]
     [:comment_count {:optional true} prim/non-negative-int]]

    :citena/FileGlobWatchGap
    [:map {:closed true}
     [:watch_id {:optional true} prim/non-empty-string]
     [:kind {:optional true} [:= :file_glob]]
     [:source_id {:optional true} prim/non-empty-string]
     [:path prim/non-empty-string]
     [:pattern prim/non-empty-string]
     [:change [:enum :added :modified]]]

    :citena/VcsRefsWatchGap
    [:map {:closed true}
     [:watch_id {:optional true} prim/non-empty-string]
     [:kind [:= :vcs_refs]]
     [:source_id {:optional true} prim/non-empty-string]
     [:ref prim/non-empty-string]
     [:pattern {:optional true} prim/non-empty-string]
     [:change [:enum :added :deleted :fast_forward :non_fast_forward]]
     [:pinned_rev {:optional true} [:ref :citena/VcsRev]]
     [:observed_rev {:optional true} [:ref :citena/VcsRev]]
     [:ancestry_status {:optional true} [:ref :citena/AncestryStatus]]]

    :citena/ThreadWatchGap
    [:map {:closed true}
     [:watch_id {:optional true} prim/non-empty-string]
     [:kind [:= :thread]]
     [:source_id {:optional true} prim/non-empty-string]
     [:path {:optional true} prim/non-empty-string]
     [:change [:enum :state_changed :labels_changed :comments_added]]
     [:details {:optional true} [:map]]]

    :citena/JsonCollectionWatchGap
    [:map {:closed true}
     [:watch_id {:optional true} prim/non-empty-string]
     [:kind [:= :json_collection]]
     [:source_id {:optional true} prim/non-empty-string]
     [:path {:optional true} prim/non-empty-string]
     [:pointer prim/rfc6901-pointer-schema]
     [:key prim/non-empty-string]
     [:change [:enum :added :modified :removed]]
     [:pinned_sha256 {:optional true} [:ref :citena/Sha256]]
     [:observed_sha256 {:optional true} [:ref :citena/Sha256]]]

    :citena/CustomWatchGap
    [:map {:closed true}
     [:watch_id {:optional true} prim/non-empty-string]
     [:kind [:ref :citena/CustomWatchKind]]
     [:source_id {:optional true} prim/non-empty-string]
     [:path {:optional true} prim/non-empty-string]
     [:change [:or :keyword prim/non-empty-string]]
     [:details {:optional true} [:map]]]

    :citena/WatchGap
    [:or
     [:ref :citena/FileGlobWatchGap]
     [:ref :citena/VcsRefsWatchGap]
     [:ref :citena/ThreadWatchGap]
     [:ref :citena/JsonCollectionWatchGap]
     [:ref :citena/CustomWatchGap]]

    :citena/FileGlobWatchEntry
    [:map {:closed true}
     [:id {:optional true} prim/non-empty-string]
     [:kind {:optional true} [:= :file_glob]]
     [:source_id {:optional true} prim/non-empty-string]
     [:patterns [:vector {:min 1} prim/non-empty-string]]
     [:pinned_paths {:optional true} [:vector prim/non-empty-string]]
     [:pinned_hashes {:optional true} [:map-of prim/non-empty-string [:ref :citena/Sha256]]]]

    :citena/VcsRefsWatchEntry
    [:map {:closed true}
     [:id {:optional true} prim/non-empty-string]
     [:kind [:= :vcs_refs]]
     [:source_id {:optional true} prim/non-empty-string]
     [:path {:optional true} prim/non-empty-string]
     [:patterns {:optional true} [:vector {:min 1} prim/non-empty-string]]
     [:pinned_refs {:optional true} [:map-of prim/non-empty-string [:ref :citena/VcsRev]]]]

    :citena/ThreadWatchEntry
    [:map {:closed true}
     [:id {:optional true} prim/non-empty-string]
     [:kind [:= :thread]]
     [:source_id {:optional true} prim/non-empty-string]
     [:path {:optional true} prim/non-empty-string]
     [:watermark {:optional true} [:ref :citena/ThreadWatermark]]]

    :citena/JsonCollectionWatchEntry
    [:map {:closed true}
     [:id {:optional true} prim/non-empty-string]
     [:kind [:= :json_collection]]
     [:source_id {:optional true} prim/non-empty-string]
     [:path {:optional true} prim/non-empty-string]
     [:pointer {:optional true} prim/rfc6901-pointer-schema]
     [:key_field prim/non-empty-string]
     [:pinned_keys {:optional true} [:vector prim/non-empty-string]]
     [:pinned_hashes {:optional true} [:map-of prim/non-empty-string [:ref :citena/Sha256]]]]

    :citena/CustomWatchEntry
    [:map {:closed true}
     [:id {:optional true} prim/non-empty-string]
     [:kind [:ref :citena/CustomWatchKind]]
     [:source_id {:optional true} prim/non-empty-string]
     [:path {:optional true} prim/non-empty-string]
     [:config {:optional true} [:map]]
     [:pinned {:optional true} [:map]]]

    :citena/WatchEntry
    [:or
     [:ref :citena/FileGlobWatchEntry]
     [:ref :citena/VcsRefsWatchEntry]
     [:ref :citena/ThreadWatchEntry]
     [:ref :citena/JsonCollectionWatchEntry]
     [:ref :citena/CustomWatchEntry]]

    :citena/WatchDocument
    [:map {:closed true}
     [:schema_version [:= 1]]
     [:watch [:vector [:ref :citena/WatchEntry]]]]

    :citena/WatchLockEntry
    [:map {:closed true}
     [:pinned_paths {:optional true} [:vector prim/non-empty-string]]
     [:pinned_hashes {:optional true} [:map-of prim/non-empty-string [:ref :citena/Sha256]]]
     [:pinned_refs {:optional true} [:map-of prim/non-empty-string [:ref :citena/VcsRev]]]
     [:watermark {:optional true} [:ref :citena/ThreadWatermark]]
     [:pinned_keys {:optional true} [:vector prim/non-empty-string]]
     [:pinned {:optional true} [:map]]
     [:updated_at {:optional true} [:ref :citena/Iso8601]]]

    :citena/WatchLockDocument
    [:map {:closed true}
     [:schema_version [:= 1]]
     [:locks [:map-of prim/non-empty-string [:ref :citena/WatchLockEntry]]]]

    :citena/DriftSummary
    (conj (count-map [:total :fresh :suppressed_outer_churn :ambient_update
                      :context_drift :quote_drift :unanchored :failed
                      :rejected_alerts :watch_gaps])
          [:stale_code_refs {:optional true} prim/non-negative-int])

    :citena/DriftReport
    [:map {:closed true}
     [:schema_version [:= 1]]
     [:strict :boolean]
     [:summary [:ref :citena/DriftSummary]]
     [:stats [:ref :citena/DriftStats]]
     [:results [:vector [:ref :citena/DriftItem]]]
     [:watch_gaps [:vector [:ref :citena/WatchGap]]]]

    :citena/AncestryStatus
    (prim/keyword-enum prim/ancestry-status-values)

    :citena/SnapshotVerdict
    [:enum :identical :outer_churn_only :kernel_changed]

    :citena/SnapshotCheckReport
    [:map {:closed true}
     [:schema_version [:= 1]]
     [:source_id prim/non-empty-string]
     [:path {:optional true} prim/non-empty-string]
     [:verdict [:ref :citena/SnapshotVerdict]]
     [:raw_changed :boolean]
     [:kernel_changed :boolean]
     [:should_update :boolean]
     [:outer_churn [:ref :citena/OuterChurnPolicy]]
     [:kernel_only :boolean]
     [:observed_file_sha256 [:ref :citena/Sha256]]
     [:baseline_file_sha256 {:optional true} [:ref :citena/Sha256]]
     [:observed_kernel_sha256 {:optional true} [:ref :citena/Sha256]]
     [:baseline_kernel_sha256 {:optional true} [:ref :citena/Sha256]]
     [:ancestry_status {:optional true} [:ref :citena/AncestryStatus]]
     [:previous_rev {:optional true} [:ref :citena/VcsRev]]
     [:observed_rev {:optional true} [:ref :citena/VcsRev]]
     [:citations_checked prim/non-negative-int]
     [:affected_citation_ids [:vector prim/non-empty-string]]
     [:message {:optional true} :string]
     [:stats [:ref :citena/DriftStats]]
     [:results [:vector [:ref :citena/DriftItem]]]
     [:witness {:optional true} [:ref :citena/DriftWitness]]
     [:redacted {:optional true} :boolean]]

    :citena/Ledger
    [:map {:closed true}
     [:schema_version [:= 1]]
     [:ledger_id {:optional true} prim/non-empty-string]
     [:description {:optional true} :string]
     [:entries [:vector [:ref :citena/ObservationEntry]]]]

    :citena/IrCitation
    (into [:map {:closed true}
           [:id {:optional true} prim/non-empty-string]]
          (concat citation-head-entries
                  [[:pinned_text {:optional true} :string]]
                  citation-tail-entries))

    :citena/IrDocument
    [:map {:closed true}
     [:schema_version [:= 1]]
     [:id {:optional true} prim/non-empty-string]
     [:title {:optional true} prim/non-empty-string]
     [:description {:optional true} :string]
     [:tags {:optional true} [:vector prim/non-empty-string]]
     [:citations {:optional true} [:vector [:ref :citena/IrCitation]]]
     [:extensions {:optional true} [:map]]
     [:nodes [:vector [:ref :citena/IrNode]]]]

    :citena/ProvenanceNode
    [:map {:closed true}
     [:id prim/non-empty-string]
     [:kind {:optional true} prim/non-empty-string]
     [:declared_disposition [:ref :citena/Disposition]]
     [:disposition [:ref :citena/Disposition]]
     [:maintainer_reasons [:ref :citena/Reasons]]
     [:agent_reasons [:ref :citena/Reasons]]
     [:citation_reasons [:vector [:map]]]
     [:non_included_citations [:vector [:map]]]
     [:rejected_alternatives [:vector [:map]]]
     [:classifier_reason {:optional true} [:ref :citena/Reason]]
     [:origin {:optional true} [:ref :citena/Origin]]
     [:verification_status {:optional true} [:ref :citena/VerificationStatus]]
     [:traces_to {:optional true} [:vector [:ref :citena/TraceTarget]]]
     [:witness_ids {:optional true} [:vector prim/non-empty-string]]
     [:citations {:optional true} [:vector [:map]]]
     [:collapsed {:optional true} :boolean]
     [:omitted_by_renderer {:optional true} :boolean]
     [:redacted {:optional true} :boolean]]

    :citena/EpistemicEdge
    [:map {:closed true}
     [:from prim/non-empty-string]
     [:to prim/non-empty-string]
     [:relation {:optional true} [:ref :citena/EdgeRelation]]
     [:warrant {:optional true} [:ref :citena/EdgeWarrant]]]

    :citena/AuthorClusters
    [:map {:closed true}
     [:works [:vector [:map]]]
     [:sources [:vector [:map]]]]

    :citena/FirstPartyFrontier
    [:map {:closed true}
     [:cited [:vector prim/non-empty-string]]
     [:original [:vector prim/non-empty-string]]
     [:uncited [:vector prim/non-empty-string]]
     [:counts (count-map [:cited :original :uncited])]]

    :citena/LedgerSummary
    (count-map [:total :confirmed :changed :inconclusive
                :expired :hash_drifted :hash_missing :release_triggered])

    :citena/LedgerProvenanceEntry
    [:map {:closed true}
     [:ledger_id {:optional true} prim/non-empty-string]
     [:as_of {:optional true} [:ref :citena/Iso8601]]
     [:summary [:ref :citena/LedgerSummary]]]

    :citena/PolicySeverity [:enum :error :warning :info]

    :citena/PolicyFinding
    [:map {:closed true}
     [:code :qualified-keyword]
     [:severity [:ref :citena/PolicySeverity]]
     [:message prim/non-empty-string]
     [:path {:optional true} [:vector [:or :keyword prim/non-empty-string prim/non-negative-int]]]
     [:details {:optional true} [:map]]
     [:redacted {:optional true} :boolean]]

    :citena/PolicyConfig
    (prim/build-policy-config-schema
     {:attestation-tier [:ref :citena/AttestationTier]})

    :citena/CheckMode (prim/keyword-enum prim/check-mode-values)

    :citena/ProviderOverride
    (prim/build-provider-descriptor-schema
     {:witness-kind prim/witness-kind-enum
      :provider-format [:ref :citena/ProviderFormat]
      :projection [:ref :citena/ProviderProjection]
      :required-base? false})

    :citena/StoreKind
    (prim/keyword-enum prim/store-kind-values)

    :citena/BareArchiveDirStore
    (prim/build-bare-archive-dir-store-schema
     {:bare-archive-kind [:= :bare_archive_dir]})

    :citena/StructuredStoreEntry
    (prim/build-structured-store-schema
     {:store-kind [:ref :citena/StoreKind]})

    :citena/StoreEntry
    (prim/build-store-entry-schema
     {:bare-archive-dir [:ref :citena/BareArchiveDirStore]
      :structured-store [:ref :citena/StructuredStoreEntry]})

    :citena/Config
    (prim/build-config-schema
     {:map-key prim/non-empty-string
      :match-mode [:ref :citena/MatchMode]
      :check-mode [:ref :citena/CheckMode]
      :drift-status [:ref :citena/DriftStatus]
      :profile [:ref :citena/SourceProfile]
      :policy-config [:ref :citena/PolicyConfig]
      :provider-override [:ref :citena/ProviderOverride]
      :route-rule [:ref :citena/RouteRule]
      :store-entry [:ref :citena/StoreEntry]
      :normalizer-id [:ref :citena/NormalizerId]})

    :citena/VerifyFailureCode
    [:or
     [:enum :quote_drift :context_drift :ambient_update :unanchored :fresh
      :stale_code_ref :watch_gaps
      :ledger_changed :ledger_expired :ledger_inconclusive :unused_witnesses]
     [:qualified-keyword {:json-schema/pattern "^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$"}]]

    :citena/UnusedWitness
    [:map {:closed true}
     [:source_id prim/non-empty-string]
     [:witness_id {:optional true} prim/non-empty-string]
     [:kind {:optional true} prim/witness-kind-enum]
     [:witness {:optional true} [:map]]
     [:redacted {:optional true} :boolean]]

    :citena/LedgerHashMismatch
    [:map {:closed true}
     [:expected [:ref :citena/Sha256]]
     [:actual [:ref :citena/Sha256]]]

    :citena/LedgerReleaseEvaluation
    [:map {:closed true}
     [:status [:enum :not_checked :applicable :before_since :changed :differs :fails :incomparable]]
     [:triggered [:vector [:enum :before_since :changed_in :differs_in :fails_in]]]
     [:target_release [:maybe prim/non-empty-string]]
     [:release_range [:maybe [:ref :citena/ReleaseRange]]]]

    :citena/LedgerEntryEvaluation
    [:map {:closed true}
     [:index prim/non-negative-int]
     [:id {:optional true} prim/non-empty-string]
     [:subject {:optional true} prim/non-empty-string]
     [:observed_at [:ref :citena/Iso8601]]
     [:outcome [:ref :citena/Outcome]]
     [:max_age_days {:optional true} prim/positive-int]
     [:age_days [:maybe :int]]
     [:age_status [:enum :not_checked :fresh :expired :future]]
     [:expired :boolean]
     [:hash_status [:enum :not_checked :matched :drifted :missing]]
     [:mismatched_hashes [:map-of prim/non-empty-string [:ref :citena/LedgerHashMismatch]]]
     [:missing_artifacts [:vector prim/non-empty-string]]
     [:release [:ref :citena/LedgerReleaseEvaluation]]
     [:flags [:vector [:enum :outcome_changed :outcome_inconclusive :expired
                       :future_observation :hash_drift :missing_artifact
                       :release_before_since :release_incomparable
                       :release_fails :release_differs :release_changed]]]
     [:details {:optional true} [:map]]]

    :citena/LedgerReport
    [:map {:closed true}
     [:ledger_id {:optional true} prim/non-empty-string]
     [:as_of [:maybe [:ref :citena/Iso8601]]]
     [:target_release [:maybe prim/non-empty-string]]
     [:entries [:vector [:ref :citena/LedgerEntryEvaluation]]]
     [:summary [:ref :citena/LedgerSummary]]]

    :citena/VerifyReport
    [:map {:closed true}
     [:schema_version [:= 1]]
     [:passed :boolean]
     [:strict :boolean]
     [:drift_skipped :boolean]
     [:exit_code [:enum 0 1]]
     [:failures [:vector [:ref :citena/VerifyFailureCode]]]
     [:policy_findings [:vector [:ref :citena/PolicyFinding]]]
     [:unused_witnesses [:vector [:ref :citena/UnusedWitness]]]
     [:drift [:ref :citena/DriftReport]]
     [:ledgers [:vector [:ref :citena/LedgerReport]]]]

    :citena/ProvenanceReport
    [:map {:closed true}
     [:schema_version [:= 1]]
     [:works [:map-of prim/non-empty-string [:map]]]
     [:witnesses [:map-of prim/non-empty-string [:map]]]
     [:nodes [:vector [:ref :citena/ProvenanceNode]]]
     [:traces_to [:vector [:ref :citena/EpistemicEdge]]]
     [:author_clusters [:ref :citena/AuthorClusters]]
     [:first_party_frontier [:ref :citena/FirstPartyFrontier]]
     [:ledgers [:vector [:ref :citena/LedgerProvenanceEntry]]]]

    :citena/EnforcementMode
    [:enum :blocking :advisory :prompt_only]

    :citena/EnforcementStrength
    [:enum :deterministic :bypassable_deterministic :hybrid :inferential :human_gate]

    :citena/EnforcementWiringStatus
    [:enum :verified :unverified :missing]

    :citena/EnforcementFailPolicy
    [:enum :fail_closed :fail_open]

    :citena/ViewModelOriginCounts
    (count-map [:cited :original :uncited])

    :citena/ViewModelDriftCounts
    (count-map [:fresh :ambient_update :context_drift :quote_drift :unanchored])

    :citena/ViewModelEnforcementCounts
    (count-map [:blocking :advisory :prompt_only])

    :citena/ViewModelSummary
    [:map {:closed true}
     [:total prim/non-negative-int]
     [:origin [:ref :citena/ViewModelOriginCounts]]
     [:drift [:ref :citena/ViewModelDriftCounts]]
     [:enforcement [:ref :citena/ViewModelEnforcementCounts]]]

    :citena/ViewModelDocument
    [:map {:closed true}
     [:id {:optional true} prim/non-empty-string]
     [:title {:optional true} prim/non-empty-string]
     [:description {:optional true} :string]
     [:tags {:optional true} [:vector prim/non-empty-string]]]

    :citena/ViewModelSection
    [:map {:closed true}
     [:id prim/non-empty-string]
     [:title {:optional true} prim/non-empty-string]
     [:level {:optional true} [:int {:min 1 :max 6}]]
     [:item_ids [:vector prim/non-empty-string]]
     [:summary [:ref :citena/ViewModelSummary]]
     [:children [:vector [:ref :citena/ViewModelSection]]]]

    :citena/ViewModelBreadcrumb
    [:map {:closed true}
     [:from prim/non-empty-string]
     [:to prim/non-empty-string]
     [:depth prim/positive-int]
     [:target_kind [:enum :node :source :witness :work]]
     [:relation {:optional true} [:ref :citena/EdgeRelation]]
     [:warrant {:optional true} [:ref :citena/EdgeWarrant]]
     [:reasons {:optional true} [:ref :citena/Reasons]]
     [:maintainer_reasons {:optional true} [:ref :citena/Reasons]]
     [:agent_reasons {:optional true} [:ref :citena/Reasons]]
     [:diverge_notes {:optional true} [:vector prim/non-empty-string]]
     [:rejected_alternatives {:optional true} [:vector [:ref :citena/RejectedAlternative]]]
     [:redacted {:optional true} :boolean]]

    :citena/ViewModelCitationDrift
    [:map {:closed true}
     [:citation_id {:optional true} prim/non-empty-string]
     [:source_id prim/non-empty-string]
     [:pin_cite_id {:optional true} prim/non-empty-string]
     [:status [:ref :citena/DriftStatus]]
     [:reason {:optional true} [:ref :citena/DriftReason]]
     [:failed :boolean]
     [:outer_churn_suppressed {:optional true} :boolean]
     [:rewrap_only {:optional true} :boolean]
     [:message {:optional true} :string]
     [:diff {:optional true} [:ref :citena/DriftDiff]]
     [:redacted {:optional true} :boolean]]

    :citena/ViewModelDriftBadge
    [:map {:closed true}
     [:status [:ref :citena/DriftStatus]]
     [:reason {:optional true} [:ref :citena/DriftReason]]
     [:failed :boolean]
     [:outer_churn_suppressed {:optional true} :boolean]
     [:rewrap_only {:optional true} :boolean]
     [:message {:optional true} :string]
     [:diff {:optional true} [:ref :citena/DriftDiff]]
     [:citations {:optional true} [:vector [:ref :citena/ViewModelCitationDrift]]]
     [:redacted {:optional true} :boolean]]

    :citena/ViewModelEnforcementBadge
    [:map {:closed true}
     [:mode [:ref :citena/EnforcementMode]]
     [:highest_strength {:optional true} [:ref :citena/EnforcementStrength]]
     [:wiring_status {:optional true} [:ref :citena/EnforcementWiringStatus]]
     [:fail_policy {:optional true} [:ref :citena/EnforcementFailPolicy]]
     [:rule_ids [:vector prim/non-empty-string]]
     [:stages [:vector prim/non-empty-string]]
     [:tools [:vector prim/non-empty-string]]
     [:buckets {:optional true} [:vector prim/non-empty-string]]]

    :citena/ViewModelItem
    [:map {:closed true}
     [:id prim/non-empty-string]
     [:kind {:optional true} prim/non-empty-string]
     [:title {:optional true} prim/non-empty-string]
     [:section_id {:optional true} prim/non-empty-string]
     [:section_path {:optional true} [:vector prim/non-empty-string]]
     [:summary {:optional true} :string]
     [:body {:optional true} :string]
     [:disposition [:ref :citena/Disposition]]
     [:verification_status {:optional true} [:ref :citena/VerificationStatus]]
     [:origin [:ref :citena/Origin]]
     [:ground_witness_ids [:vector prim/non-empty-string]]
     [:ground_source_ids [:vector prim/non-empty-string]]
     [:ground_work_ids [:vector prim/non-empty-string]]
     [:pin_cite_ids [:vector prim/non-empty-string]]
     [:reasoning_breadcrumbs [:vector [:ref :citena/ViewModelBreadcrumb]]]
     [:maintainer_reasons [:ref :citena/Reasons]]
     [:agent_reasons [:ref :citena/Reasons]]
     [:diverge_notes [:vector prim/non-empty-string]]
     [:rejected_alternatives [:vector [:ref :citena/RejectedAlternative]]]
     [:drift_badge [:ref :citena/ViewModelDriftBadge]]
     [:enforcement_badge [:ref :citena/ViewModelEnforcementBadge]]
     [:redacted {:optional true} :boolean]]

    :citena/PinCiteCard
    [:map {:closed true}
     [:pin_cite_id prim/non-empty-string]
     [:source_id prim/non-empty-string]
     [:witness_id {:optional true} prim/non-empty-string]
     [:kind {:optional true} prim/witness-kind-enum]
     [:work_id {:optional true} prim/non-empty-string]
     [:work {:optional true} [:ref :citena/Work]]
     [:title {:optional true} prim/non-empty-string]
     [:authors {:optional true} [:vector prim/non-empty-string]]
     [:year {:optional true} :int]
     [:path {:optional true} prim/non-empty-string]
     [:container {:optional true} [:ref :citena/Container]]
     [:span {:optional true} [:ref :citena/SpanSelector]]
     [:excerpt {:optional true} :string]
     [:hashes {:optional true} [:ref :citena/AnchorHashes]]
     [:url {:optional true} prim/non-empty-string]
     [:version_url {:optional true} prim/non-empty-string]
     [:version_date {:optional true} [:ref :citena/Iso8601]]
     [:visibility {:optional true} [:ref :citena/Visibility]]
     [:private {:optional true} :boolean]
     [:copyrighted {:optional true} :boolean]
     [:redacted {:optional true} :boolean]]

    :citena/ViewModel
    [:map {:closed true}
     [:schema_version [:= 1]]
     [:document {:optional true} [:ref :citena/ViewModelDocument]]
     [:summary [:ref :citena/ViewModelSummary]]
     [:sections [:vector [:ref :citena/ViewModelSection]]]
     [:items [:vector [:ref :citena/ViewModelItem]]]
     [:pin_cite_cards [:map-of prim/non-empty-string [:ref :citena/PinCiteCard]]]
     [:ledgers [:vector [:ref :citena/LedgerProvenanceEntry]]]]}
   (build-witness-schemas {:ns "citena" :witness-ref :citena/Witness})
   (build-ir-node-schemas {:ns "citena" :node-ref :citena/IrNode})))

(def default-export-roots
  "Maps exported schema base names to their root registry schema key."
  {"citations" :citena/CitationsManifest
   "config" :citena/Config
   "drift-report" :citena/DriftReport
   "ir" :citena/IrDocument
   "ledger" :citena/Ledger
   "normalizer" :citena/NormalizerOutput
   "policy" :citena/PolicyConfig
   "provenance" :citena/ProvenanceReport
   "routes" :citena/RouteTable
   "snapshot-check" :citena/SnapshotCheckReport
   "sources" :citena/SourcesCatalog
   "thread-snapshot" :citena/ThreadSnapshot
   "verify-report" :citena/VerifyReport
   "view-model" :citena/ViewModel
   "watch" :citena/WatchDocument
   "watch-lock" :citena/WatchLockDocument})
