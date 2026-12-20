(ns citena.schema
  "Authoritative closed Malli schemas, extensible domain registry seam, and
  offline Draft 2020-12 JSON Schema exporter for citena."
  (:require
   [cheshire.core :as json]
   [citena.defaults :as defaults]
   [citena.result :as result]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [clojure.walk :as walk]
   [malli.core :as m]
   [malli.error :as me]
   [malli.json-schema :as json-schema]
   [malli.registry :as mr]
   [malli.transform :as mt]))

(def ^:private non-empty-string
  [:string {:min 1}])

(def ^:private sha256-digest
  [:re {:error/message "must be sha256:<64 lowercase hex chars>"}
   #"^sha256:[0-9a-f]{64}$"])

(def ^:private git-rev
  [:re {:error/message "must be a 7-64 char lowercase hex commit hash"}
   #"^[0-9a-f]{7,64}$"])

(def ^:private iso8601-string
  [:re {:error/message "must be an ISO-8601 date or timestamp string"}
   #"^\d{4}-\d{2}-\d{2}(?:T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2}))?$"])

(def ^:private visibility-schema
  [:enum :public :private :copyrighted])

(def ^:private witness-metadata-entries
  [[:work_id {:optional true} non-empty-string]
   [:title {:optional true} non-empty-string]
   [:authors {:optional true} [:vector non-empty-string]]
   [:visibility {:optional true} visibility-schema]
   [:private {:optional true} :boolean]
   [:copyrighted {:optional true} :boolean]
   [:license {:optional true} non-empty-string]
   [:notes {:optional true} :string]])

(defn- closed-witness
  [kind fields]
  (into [:map {:closed true}
         [:witness_id non-empty-string]
         [:kind [:= kind]]]
        (concat fields witness-metadata-entries)))

(def ^:private ir-common-node-entries
  [[:id non-empty-string]
   [:title {:optional true} non-empty-string]
   [:disposition {:optional true} [:ref :citena/Disposition]]
   [:reasons {:optional true} [:ref :citena/Reasons]]
   [:citations {:optional true} [:vector [:ref :citena/IrCitation]]]
   [:traces_to {:optional true} [:vector non-empty-string]]
   [:origin {:optional true} [:ref :citena/Origin]]
   [:verification_status {:optional true} [:ref :citena/VerificationStatus]]
   [:rejected_alternatives {:optional true} [:vector [:ref :citena/RejectedAlternative]]]
   [:witness_ids {:optional true} [:vector non-empty-string]]
   [:tags {:optional true} [:vector non-empty-string]]
   [:extensions {:optional true} [:map]]])

(defn- closed-ir-node
  [kind fields]
  (into [:map {:closed true}
         [:kind [:= kind]]]
        (concat ir-common-node-entries fields)))

(def ^:private core-definitions
  {:citena/NonEmptyString non-empty-string
   :citena/Sha256 sha256-digest
   :citena/GitRev git-rev
   :citena/Iso8601 iso8601-string
   :citena/Audience [:enum :maintainer :agent]
   :citena/Mode [:enum :transclude :cite :diverge :absence]
   :citena/Disposition [:enum :included :omitted :rejected :superseded]
   :citena/VerificationStatus [:enum :verified :partial :unverified :unsupported]
   :citena/Origin [:enum :original :derived :untraced]
   :citena/MatchMode [:enum :raw_markdown :rendered_text]
   :citena/Outcome [:enum :confirmed :changed :inconclusive]
   :citena/Visibility visibility-schema

   :citena/Reason
   [:map {:closed true}
    [:audience [:ref :citena/Audience]]
    [:text non-empty-string]]

   :citena/Reasons
   [:vector [:ref :citena/Reason]]

   :citena/ReleaseRange
   [:map {:closed true}
    [:since {:optional true} non-empty-string]
    [:changed_in {:optional true} non-empty-string]
    [:differs_in {:optional true} non-empty-string]
    [:fails_in {:optional true} non-empty-string]]

   :citena/RejectedAlternative
   [:map {:closed true}
    [:option non-empty-string]
    [:reasons [:ref :citena/Reasons]]
    [:witness_ids {:optional true} [:vector non-empty-string]]]

   :citena/Work
   [:map {:closed true}
    [:work_id non-empty-string]
    [:title non-empty-string]
    [:authors {:optional true} [:vector non-empty-string]]
    [:publisher {:optional true} non-empty-string]
    [:year {:optional true} :int]
    [:identifiers {:optional true} [:map-of non-empty-string non-empty-string]]
    [:url {:optional true} non-empty-string]
    [:notes {:optional true} :string]]

   :citena/GitSpanWitness
   (closed-witness :git_span
                   [[:repo non-empty-string]
                    [:rev [:ref :citena/GitRev]]
                    [:path non-empty-string]
                    [:accessed_at {:optional true} [:ref :citena/Iso8601]]])

   :citena/WebDocWitness
   (closed-witness :web_doc
                   [[:url non-empty-string]
                    [:snapshot_sha256 {:optional true} [:ref :citena/Sha256]]
                    [:retrieved_at {:optional true} [:ref :citena/Iso8601]]
                    [:archive_url {:optional true} non-empty-string]
                    [:etag {:optional true} non-empty-string]
                    [:last_modified {:optional true} non-empty-string]])

   :citena/LocalFileWitness
   (closed-witness :local_file
                   [[:path non-empty-string]])

   :citena/LocalCliWitness
   (closed-witness :local_cli
                   [[:command [:vector {:min 1} non-empty-string]]
                    [:tool {:optional true} non-empty-string]
                    [:version {:optional true} non-empty-string]
                    [:observed_at {:optional true} [:ref :citena/Iso8601]]
                    [:exit_code {:optional true} :int]
                    [:snapshot_sha256 {:optional true} [:ref :citena/Sha256]]
                    [:stderr_sha256 {:optional true} [:ref :citena/Sha256]]])

   :citena/ExperimentWitness
   (closed-witness :experiment
                   [[:experiment_id non-empty-string]
                    [:observed_at [:ref :citena/Iso8601]]
                    [:protocol {:optional true} non-empty-string]
                    [:harness {:optional true} non-empty-string]
                    [:model {:optional true} non-empty-string]
                    [:artifact_hashes {:optional true} [:map-of non-empty-string [:ref :citena/Sha256]]]
                    [:details {:optional true} [:map]]])

   :citena/BibliographicWitness
   (closed-witness :bibliographic
                   [[:publisher {:optional true} non-empty-string]
                    [:venue {:optional true} non-empty-string]
                    [:edition {:optional true} non-empty-string]
                    [:year {:optional true} :int]
                    [:isbn {:optional true} non-empty-string]
                    [:doi {:optional true} non-empty-string]
                    [:url {:optional true} non-empty-string]
                    [:pages {:optional true} non-empty-string]])

   :citena/Witness
   [:multi {:dispatch :kind}
    [:git_span [:ref :citena/GitSpanWitness]]
    [:web_doc [:ref :citena/WebDocWitness]]
    [:local_file [:ref :citena/LocalFileWitness]]
    [:local_cli [:ref :citena/LocalCliWitness]]
    [:experiment [:ref :citena/ExperimentWitness]]
    [:bibliographic [:ref :citena/BibliographicWitness]]]

   :citena/HeadingSectionContainer
   [:map {:closed true}
    [:kind [:= :heading_section]]
    [:heading_path [:vector {:min 1} non-empty-string]]
    [:occurrence {:optional true} [:int {:min 1}]]]

   :citena/ParagraphContainer
   [:map {:closed true}
    [:kind [:= :paragraph]]
    [:heading_path {:optional true} [:vector non-empty-string]]
    [:index [:int {:min 0}]]
    [:occurrence {:optional true} [:int {:min 1}]]]

   :citena/ListItemContainer
   [:map {:closed true}
    [:kind [:= :list_item]]
    [:heading_path {:optional true} [:vector non-empty-string]]
    [:index [:int {:min 0}]]
    [:occurrence {:optional true} [:int {:min 1}]]]

   :citena/BlockquoteContainer
   [:map {:closed true}
    [:kind [:= :blockquote]]
    [:heading_path {:optional true} [:vector non-empty-string]]
    [:index [:int {:min 0}]]
    [:occurrence {:optional true} [:int {:min 1}]]]

   :citena/FencedCodeContainer
   [:map {:closed true}
    [:kind [:= :fenced_code]]
    [:heading_path {:optional true} [:vector non-empty-string]]
    [:lang {:optional true} :string]
    [:index [:int {:min 0}]]
    [:occurrence {:optional true} [:int {:min 1}]]]

   :citena/TableContainer
   [:map {:closed true}
    [:kind [:= :table]]
    [:heading_path {:optional true} [:vector non-empty-string]]
    [:index [:int {:min 0}]]
    [:occurrence {:optional true} [:int {:min 1}]]]

   :citena/CodeFormContainer
   [:map {:closed true}
    [:kind [:= :code_form]]
    [:language non-empty-string]
    [:node_type non-empty-string]
    [:symbol_path [:vector {:min 1} non-empty-string]]
    [:occurrence {:optional true} [:int {:min 1}]]]

   :citena/Container
   [:multi {:dispatch :kind}
    [:heading_section [:ref :citena/HeadingSectionContainer]]
    [:paragraph [:ref :citena/ParagraphContainer]]
    [:list_item [:ref :citena/ListItemContainer]]
    [:blockquote [:ref :citena/BlockquoteContainer]]
    [:fenced_code [:ref :citena/FencedCodeContainer]]
    [:table [:ref :citena/TableContainer]]
    [:code_form [:ref :citena/CodeFormContainer]]]

   :citena/ExactSpan
   [:map {:closed true}
    [:exact non-empty-string]
    [:match_mode [:ref :citena/MatchMode]]
    [:prefix {:optional true} :string]
    [:suffix {:optional true} :string]
    [:occurrence {:optional true} [:int {:min 1}]]]

   :citena/BorderSpan
   [:map {:closed true}
    [:start non-empty-string]
    [:end non-empty-string]
    [:match_mode [:ref :citena/MatchMode]]
    [:prefix {:optional true} :string]
    [:suffix {:optional true} :string]
    [:occurrence {:optional true} [:int {:min 1}]]]

   :citena/SpanSelector
   [:or
    [:ref :citena/ExactSpan]
    [:ref :citena/BorderSpan]]

   :citena/AnchorHashes
   [:map {:closed true}
    [:file_sha256 [:ref :citena/Sha256]]
    [:container_exact_sha256 {:optional true} [:ref :citena/Sha256]]
    [:container_norm_sha256 {:optional true} [:ref :citena/Sha256]]
    [:quote_sha256 [:ref :citena/Sha256]]]

   :citena/Anchor
   [:map {:closed true}
    [:source_id non-empty-string]
    [:path {:optional true} non-empty-string]
    [:container {:optional true} [:ref :citena/Container]]
    [:span [:ref :citena/SpanSelector]]
    [:hashes [:ref :citena/AnchorHashes]]]

   :citena/Citation
   [:map {:closed true}
    [:source_id non-empty-string]
    [:mode [:ref :citena/Mode]]
    [:verification_status {:optional true} [:ref :citena/VerificationStatus]]
    [:path {:optional true} non-empty-string]
    [:container {:optional true} [:ref :citena/Container]]
    [:span {:optional true} [:ref :citena/SpanSelector]]
    [:hashes {:optional true} [:ref :citena/AnchorHashes]]
    [:origin {:optional true} [:ref :citena/Origin]]
    [:disposition {:optional true} [:ref :citena/Disposition]]
    [:reasons {:optional true} [:ref :citena/Reasons]]
    [:traces_to {:optional true} [:vector non-empty-string]]
    [:release_range {:optional true} [:ref :citena/ReleaseRange]]
    [:notes {:optional true} :string]]

   :citena/CitationsManifest
   [:map {:closed true}
    [:schema_version [:= 1]]
    [:citations [:vector [:ref :citena/Citation]]]
    [:origin {:optional true} [:ref :citena/Origin]]
    [:disposition {:optional true} [:ref :citena/Disposition]]
    [:verification_status {:optional true} [:ref :citena/VerificationStatus]]
    [:traces_to {:optional true} [:vector non-empty-string]]
    [:reasons {:optional true} [:ref :citena/Reasons]]
    [:rejected_alternatives {:optional true} [:vector [:ref :citena/RejectedAlternative]]]
    [:release_range {:optional true} [:ref :citena/ReleaseRange]]]

   :citena/SourceEntry
   [:map {:closed true}
    [:witness [:ref :citena/Witness]]
    [:path {:optional true} non-empty-string]
    [:container {:optional true} [:ref :citena/Container]]
    [:span {:optional true} [:ref :citena/SpanSelector]]
    [:hashes {:optional true} [:ref :citena/AnchorHashes]]
    [:tags {:optional true} [:vector non-empty-string]]
    [:notes {:optional true} :string]]

   :citena/SourcesCatalog
   [:map {:closed true}
    [:schema_version [:= 1]]
    [:works {:optional true} [:map-of non-empty-string [:ref :citena/Work]]]
    [:sources [:map-of non-empty-string [:ref :citena/SourceEntry]]]]

   :citena/ObservationEntry
   [:map {:closed true}
    [:id {:optional true} non-empty-string]
    [:subject {:optional true} non-empty-string]
    [:observed_at [:ref :citena/Iso8601]]
    [:outcome [:ref :citena/Outcome]]
    [:artifact_hashes [:map-of non-empty-string [:ref :citena/Sha256]]]
    [:max_age_days {:optional true} [:int {:min 1}]]
    [:release_range {:optional true} [:ref :citena/ReleaseRange]]
    [:witness_ids {:optional true} [:vector non-empty-string]]
    [:reasons {:optional true} [:ref :citena/Reasons]]
    [:details {:optional true} [:map]]]

   :citena/DriftStatus [:enum :fresh :ambient-update :context-drift :quote-drift :unanchored]
   :citena/DriftReason [:enum :unchanged :ambient-edit :rewrap-only :semantic-edit
                        :quote-changed :missing-file :missing-container
                        :ambiguous-container :missing-span :ambiguous-span
                        :border-mismatch :source-missing :invalid-anchor
                        :no-local-snapshot :unanchored-witness :snapshot-mismatch]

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
    [:quote_sha256 {:optional true} [:ref :citena/Sha256]]]

   :citena/DriftWitness
   [:map {:closed true}
    [:witness_id non-empty-string]
    [:kind [:enum :git_span :web_doc :local_file :local_cli :experiment :bibliographic]]
    [:path {:optional true} non-empty-string]
    [:visibility {:optional true} visibility-schema]
    [:private {:optional true} :boolean]
    [:copyrighted {:optional true} :boolean]
    [:redacted {:optional true} :boolean]]

   :citena/DriftItem
   [:map {:closed true}
    [:citation_id {:optional true} non-empty-string]
    [:source_id non-empty-string]
    [:path {:optional true} non-empty-string]
    [:disposition {:optional true} [:ref :citena/Disposition]]
    [:status [:ref :citena/DriftStatus]]
    [:reason [:ref :citena/DriftReason]]
    [:rewrap_only {:optional true} :boolean]
    [:whole_file {:optional true} :boolean]
    [:failed :boolean]
    [:rejected_alert {:optional true} :boolean]
    [:message {:optional true} :string]
    [:pinned_hashes {:optional true} [:ref :citena/AnchorHashes]]
    [:observed_hashes {:optional true} [:ref :citena/ObservedHashes]]
    [:diff {:optional true} [:ref :citena/DriftDiff]]
    [:witness {:optional true} [:ref :citena/DriftWitness]]
    [:redacted {:optional true} :boolean]]

   :citena/WatchGap
   [:map {:closed true}
    [:source_id {:optional true} non-empty-string]
    [:path non-empty-string]
    [:pattern non-empty-string]
    [:change [:enum :added :modified]]]

   :citena/WatchEntry
   [:map {:closed true}
    [:source_id {:optional true} non-empty-string]
    [:patterns [:vector {:min 1} non-empty-string]]
    [:pinned_paths {:optional true} [:vector non-empty-string]]
    [:pinned_hashes {:optional true} [:map-of non-empty-string [:ref :citena/Sha256]]]]

   :citena/WatchDocument
   [:or
    [:vector [:ref :citena/WatchEntry]]
    [:map {:closed true}
     [:schema_version {:optional true} [:= 1]]
     [:watch [:vector [:ref :citena/WatchEntry]]]]]

   :citena/DriftSummary
   [:map {:closed true}
    [:total [:int {:min 0}]]
    [:fresh [:int {:min 0}]]
    [:ambient-update [:int {:min 0}]]
    [:context-drift [:int {:min 0}]]
    [:quote-drift [:int {:min 0}]]
    [:unanchored [:int {:min 0}]]
    [:failed [:int {:min 0}]]
    [:rejected_alerts [:int {:min 0}]]
    [:watch_gaps [:int {:min 0}]]]

   :citena/DriftReport
   [:map {:closed true}
    [:schema_version [:= 1]]
    [:strict :boolean]
    [:summary [:ref :citena/DriftSummary]]
    [:results [:vector [:ref :citena/DriftItem]]]
    [:watch_gaps [:vector [:ref :citena/WatchGap]]]]

   :citena/Ledger
   [:map {:closed true}
    [:schema_version [:= 1]]
    [:ledger_id {:optional true} non-empty-string]
    [:description {:optional true} :string]
    [:entries [:vector [:ref :citena/ObservationEntry]]]]

   :citena/IrCitation
   [:map {:closed true}
    [:id {:optional true} non-empty-string]
    [:citation_id {:optional true} non-empty-string]
    [:source_id non-empty-string]
    [:mode [:ref :citena/Mode]]
    [:verification_status {:optional true} [:ref :citena/VerificationStatus]]
    [:path {:optional true} non-empty-string]
    [:container {:optional true} [:ref :citena/Container]]
    [:span {:optional true} [:ref :citena/SpanSelector]]
    [:hashes {:optional true} [:ref :citena/AnchorHashes]]
    [:quote {:optional true} :string]
    [:origin {:optional true} [:ref :citena/Origin]]
    [:disposition {:optional true} [:ref :citena/Disposition]]
    [:reasons {:optional true} [:ref :citena/Reasons]]
    [:traces_to {:optional true} [:vector non-empty-string]]
    [:release_range {:optional true} [:ref :citena/ReleaseRange]]
    [:notes {:optional true} :string]]

   :citena/IrSectionNode
   (closed-ir-node :section
                   [[:level {:optional true} [:int {:min 1 :max 6}]]
                    [:body {:optional true} :string]
                    [:slots {:optional true} [:vector non-empty-string]]
                    [:children [:vector [:ref :citena/IrNode]]]])

   :citena/IrProseNode
   (closed-ir-node :prose
                   [[:level {:optional true} [:int {:min 1 :max 6}]]
                    [:body :string]
                    [:slots {:optional true} [:vector non-empty-string]]])

   :citena/IrExcerptNode
   (closed-ir-node :excerpt
                   [[:source_id {:optional true} non-empty-string]
                    [:citation_id {:optional true} non-empty-string]
                    [:quote {:optional true} :string]
                    [:body {:optional true} :string]
                    [:slots {:optional true} [:vector non-empty-string]]])

   :citena/IrObservationNode
   (closed-ir-node :observation
                   [[:ledger_id {:optional true} non-empty-string]
                    [:entry_id {:optional true} non-empty-string]
                    [:subject {:optional true} non-empty-string]
                    [:body {:optional true} :string]
                    [:slots {:optional true} [:vector non-empty-string]]
                    [:details {:optional true} [:map]]])

   :citena/IrBibliographicNode
   (closed-ir-node :bibliographic
                   [[:work_id {:optional true} non-empty-string]
                    [:witness_id {:optional true} non-empty-string]
                    [:body {:optional true} :string]
                    [:slots {:optional true} [:vector non-empty-string]]])

   :citena/IrCombineNode
   (closed-ir-node :combine
                   [[:level {:optional true} [:int {:min 1 :max 6}]]
                    [:separator {:optional true} :string]
                    [:body {:optional true} :string]
                    [:slots {:optional true} [:vector non-empty-string]]
                    [:children [:vector [:ref :citena/IrNode]]]])

   :citena/IrSynthesizeNode
   (closed-ir-node :synthesize
                   [[:level {:optional true} [:int {:min 1 :max 6}]]
                    [:prompt non-empty-string]
                    [:model non-empty-string]
                    [:params {:optional true} [:map]]
                    [:lock_id {:optional true} non-empty-string]
                    [:children [:vector [:ref :citena/IrNode]]]])

   :citena/IrNode
   [:multi {:dispatch :kind}
    [:section [:ref :citena/IrSectionNode]]
    [:prose [:ref :citena/IrProseNode]]
    [:excerpt [:ref :citena/IrExcerptNode]]
    [:observation [:ref :citena/IrObservationNode]]
    [:bibliographic [:ref :citena/IrBibliographicNode]]
    [:combine [:ref :citena/IrCombineNode]]
    [:synthesize [:ref :citena/IrSynthesizeNode]]]

   :citena/IrDocument
   [:map {:closed true}
    [:schema_version [:= 1]]
    [:id {:optional true} non-empty-string]
    [:title {:optional true} non-empty-string]
    [:description {:optional true} :string]
    [:tags {:optional true} [:vector non-empty-string]]
    [:citations {:optional true} [:vector [:ref :citena/IrCitation]]]
    [:extensions {:optional true} [:map]]
    [:nodes [:vector [:ref :citena/IrNode]]]]

   :citena/SynthStatus
   [:enum :fresh :stale-inputs :stale-prompt :stale-config :missing-lock :corrupt-output]

   :citena/SynthLockEntry
   [:map {:closed true}
    [:node_id non-empty-string]
    [:input_hash [:ref :citena/Sha256]]
    [:prompt_hash [:ref :citena/Sha256]]
    [:config_hash [:ref :citena/Sha256]]
    [:output_hash [:ref :citena/Sha256]]
    [:output :string]
    [:model {:optional true} non-empty-string]
    [:params {:optional true} [:map]]
    [:input_ids {:optional true} [:vector non-empty-string]]
    [:witness_ids {:optional true} [:vector non-empty-string]]
    [:source_ids {:optional true} [:vector non-empty-string]]
    [:redacted {:optional true} :boolean]]

   :citena/SynthLock
   [:map {:closed true}
    [:schema_version [:= 1]]
    [:entries [:map-of non-empty-string [:ref :citena/SynthLockEntry]]]]

   :citena/ProvenanceNode
   [:map {:closed true}
    [:id non-empty-string]
    [:kind {:optional true} non-empty-string]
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
    [:traces_to {:optional true} [:vector non-empty-string]]
    [:witness_ids {:optional true} [:vector non-empty-string]]
    [:citations {:optional true} [:vector [:map]]]
    [:collapsed {:optional true} :boolean]
    [:omitted_by_renderer {:optional true} :boolean]
    [:redacted {:optional true} :boolean]]

   :citena/TraceEdge
   [:map {:closed true}
    [:from non-empty-string]
    [:to non-empty-string]]

   :citena/AuthorClusters
   [:map {:closed true}
    [:works [:vector [:map]]]
    [:sources [:vector [:map]]]]

   :citena/FirstPartyFrontier
   [:map {:closed true}
    [:original [:vector non-empty-string]]
    [:derived [:vector non-empty-string]]
    [:untraced [:vector non-empty-string]]
    [:counts [:map {:closed true}
              [:original [:int {:min 0}]]
              [:derived [:int {:min 0}]]
              [:untraced [:int {:min 0}]]]]]

   :citena/SynthProvenanceEntry
   [:map {:closed true}
    [:node_id non-empty-string]
    [:status [:ref :citena/SynthStatus]]
    [:input_hash {:optional true} [:ref :citena/Sha256]]
    [:prompt_hash {:optional true} [:ref :citena/Sha256]]
    [:config_hash {:optional true} [:ref :citena/Sha256]]
    [:output_hash {:optional true} [:ref :citena/Sha256]]
    [:model {:optional true} non-empty-string]
    [:redacted {:optional true} :boolean]]

   :citena/LedgerSummary
   [:map {:closed true}
    [:total [:int {:min 0}]]
    [:confirmed [:int {:min 0}]]
    [:changed [:int {:min 0}]]
    [:inconclusive [:int {:min 0}]]
    [:expired [:int {:min 0}]]
    [:hash_drifted [:int {:min 0}]]
    [:hash_missing [:int {:min 0}]]
    [:release_triggered [:int {:min 0}]]]

   :citena/LedgerProvenanceEntry
   [:map {:closed true}
    [:ledger_id {:optional true} non-empty-string]
    [:as_of {:optional true} [:ref :citena/Iso8601]]
    [:summary [:ref :citena/LedgerSummary]]]

   :citena/ProvenanceReport
   [:map {:closed true}
    [:schema_version [:= 1]]
    [:works [:map-of non-empty-string [:map]]]
    [:witnesses [:map-of non-empty-string [:map]]]
    [:nodes [:vector [:ref :citena/ProvenanceNode]]]
    [:traces_to [:vector [:ref :citena/TraceEdge]]]
    [:author_clusters [:ref :citena/AuthorClusters]]
    [:first_party_frontier [:ref :citena/FirstPartyFrontier]]
    [:synthesis [:vector [:ref :citena/SynthProvenanceEntry]]]
    [:ledgers [:vector [:ref :citena/LedgerProvenanceEntry]]]]})

(def default-export-roots
  "Maps exported schema base names to their root registry schema key."
  {"citations" :citena/CitationsManifest
   "drift-report" :citena/DriftReport
   "ir" :citena/IrDocument
   "ledger" :citena/Ledger
   "provenance" :citena/ProvenanceReport
   "sources" :citena/SourcesCatalog
   "synth-lock" :citena/SynthLock
   "watch" :citena/WatchDocument})

(defn base-registry
  "Returns the immutable map of core citena Malli schema definitions."
  []
  core-definitions)

(defn extend-registry
  "Returns a merged schema registry map combining core citena schemas with
  caller or downstream domain extensions."
  [extensions]
  (merge core-definitions extensions))

(defn- malli-registry
  [definitions]
  (mr/composite-registry (m/default-schemas) definitions))

(defn schema-for
  "Compiles the Malli schema for `schema-key` against `definitions` (defaulting
  to `base-registry`)."
  ([schema-key]
   (schema-for schema-key core-definitions))
  ([schema-key definitions]
   (m/schema [:ref schema-key] {:registry (malli-registry definitions)})))

(defn- keywordize-keys-deep
  [x]
  (cond
    (map? x)
    (reduce-kv (fn [acc k v]
                 (assoc acc (if (string? k) (keyword k) k) (keywordize-keys-deep v)))
               {}
               x)

    (vector? x) (mapv keywordize-keys-deep x)
    (sequential? x) (mapv keywordize-keys-deep x)
    :else x))

(defn- prepare-multi-dispatch
  [schema _options]
  (let [dispatch (:dispatch (m/properties schema))]
    (when (keyword? dispatch)
      (let [dispatch-str (name dispatch)]
        {:enter (fn [x]
                  (if (map? x)
                    (let [has-kw? (contains? x dispatch)
                          raw-v (if has-kw?
                                  (get x dispatch)
                                  (get x dispatch-str))]
                      (if (or has-kw? (contains? x dispatch-str))
                        (-> (if has-kw? x (dissoc x dispatch-str))
                            (assoc dispatch (if (string? raw-v) (keyword raw-v) raw-v)))
                        x))
                    x))}))))

(defn- open-map-decoder
  [schema _options]
  (when (empty? (m/children schema))
    {:enter (fn [x]
              (if (map? x)
                (keywordize-keys-deep x)
                x))}))

(def ^:private ingestion-transformer
  (mt/transformer
   {:decoders {:multi {:compile prepare-multi-dispatch}
               :map {:compile open-map-decoder}}}
   (mt/json-transformer {::mt/keywordize-map-keys true})))

(defn decode
  "Decodes parsed YAML/JSON data `value` against `schema-key` using Malli's
  JSON transformer (keywordizing schema `:map` keys, coercing `:enum`/`:=`
  keywords and `:multi` dispatch tags, deep-keywordizing open `[:map]`
  payloads, and preserving string keys on `:map-of` entries)."
  ([schema-key value]
   (decode schema-key value {}))
  ([schema-key value {:keys [registry] :or {registry core-definitions}}]
   (m/decode (schema-for schema-key registry) value ingestion-transformer)))

(defn- check-hash-co-presence
  [path hashes]
  (let [has-exact? (contains? hashes :container_exact_sha256)
        has-norm? (contains? hashes :container_norm_sha256)]
    (if (not= has-exact? has-norm?)
      [(result/error :schema/incomplete-container-hashes
                     "container_exact_sha256 and container_norm_sha256 must either both be present or both be omitted"
                     path)]
      [])))

(defn- check-container-hash-pair
  "Validates bidirectional `container` <-> `container_*_sha256` pairing on
  self-contained records that cannot inherit a container from `sources.yaml`."
  [path container hashes]
  (let [co-errs (check-hash-co-presence (conj path :hashes) hashes)]
    (if (seq co-errs)
      co-errs
      (let [has-container? (some? container)
            has-both? (and (contains? hashes :container_exact_sha256)
                           (contains? hashes :container_norm_sha256))]
        (cond
          (and has-container? (not has-both?))
          [(result/error :schema/missing-container-hashes
                         "Anchors with a container must include both container_exact_sha256 and container_norm_sha256"
                         (conj path :hashes))]

          (and (not has-container?) has-both?)
          [(result/error :schema/unexpected-container-hashes
                         "Whole-file anchors without a container must omit container_exact_sha256 and container_norm_sha256"
                         (conj path :hashes))]

          :else [])))))

(defn- check-overlay-hash-pair
  "Validates unresolved citation overlays: enforces co-presence and requires
  both container hashes when `:container` is present, while allowing omitted
  `:container` with both container hashes (inherited from `sources.yaml`)."
  [path container hashes]
  (let [co-errs (check-hash-co-presence (conj path :hashes) hashes)]
    (if (seq co-errs)
      co-errs
      (let [has-container? (some? container)
            has-both? (and (contains? hashes :container_exact_sha256)
                           (contains? hashes :container_norm_sha256))]
        (if (and has-container? (not has-both?))
          [(result/error :schema/missing-container-hashes
                         "Citations with a container must include both container_exact_sha256 and container_norm_sha256"
                         (conj path :hashes))]
          [])))))

(defn- invariant-errors
  [schema-key value]
  (case schema-key
    :citena/AnchorHashes
    (check-hash-co-presence [] value)

    :citena/Anchor
    (check-container-hash-pair [] (:container value) (:hashes value))

    :citena/SourceEntry
    (if (contains? value :hashes)
      (check-container-hash-pair [] (:container value) (:hashes value))
      [])

    :citena/SourcesCatalog
    (into []
          (mapcat (fn [[source-id entry]]
                    (if (contains? entry :hashes)
                      (check-container-hash-pair [:sources source-id]
                                                 (:container entry)
                                                 (:hashes entry))
                      [])))
          (:sources value))

    :citena/Citation
    (if (contains? value :hashes)
      (check-overlay-hash-pair [] (:container value) (:hashes value))
      [])

    :citena/CitationsManifest
    (into []
          (mapcat (fn [[idx citation]]
                    (if (contains? citation :hashes)
                      (check-overlay-hash-pair [:citations idx]
                                               (:container citation)
                                               (:hashes citation))
                      [])))
          (map-indexed vector (:citations value)))

    []))

(defn- explain->errors
  [explanation]
  (let [with-msgs (me/with-error-messages explanation)
        fallback (pr-str (me/humanize explanation))]
    (mapv (fn [{:keys [in message]}]
            (result/error :schema/invalid
                          (or message fallback)
                          (vec in)))
          (:errors with-msgs))))

(defn validate
  "Validates `value` against `schema-key` (and cross-field anchor invariants),
  returning a `citena.result` envelope."
  ([schema-key value]
   (validate schema-key value {}))
  ([schema-key value {:keys [registry] :or {registry core-definitions}}]
   (let [compiled (schema-for schema-key registry)]
     (if-let [explanation (m/explain compiled value)]
       (result/errors (explain->errors explanation))
       (let [inv-errs (invariant-errors schema-key value)]
         (if (seq inv-errs)
           (result/errors inv-errs)
           (result/ok value)))))))

(defn- ref-key->def-name
  [k]
  (if (keyword? k)
    (if-let [ns-part (namespace k)]
      (str ns-part "." (name k))
      (name k))
    (str k)))

(defn- normalize-ref-string
  [s defs-path]
  (-> s
      (string/replace #"^#/definitions/" defs-path)
      (string/replace #"^#/$defs/" defs-path)))

(defn- collect-and-normalize-defs
  [schema-map defs-path]
  (let [collected (atom {})
        rewrite (fn rewrite [node]
                  (cond
                    (map? node)
                    (let [nested (merge (get node :$defs)
                                        (get node :definitions)
                                        (get node "$defs")
                                        (get node "definitions"))
                          _ (when (map? nested)
                              (doseq [[k v] nested]
                                (let [dk (ref-key->def-name k)]
                                  (when-not (contains? @collected dk)
                                    (swap! collected assoc dk (rewrite v))))))
                          cleaned (dissoc node :$defs :definitions "$defs" "definitions")]
                      (reduce-kv (fn [acc k v]
                                   (let [nk (if (keyword? k) (name k) k)
                                         nv (cond
                                              (and (= nk "$ref") (string? v))
                                              (normalize-ref-string v defs-path)

                                              (and (= nk "const") (keyword? v))
                                              (name v)

                                              :else (rewrite v))]
                                     (assoc acc nk nv)))
                                 {}
                                 cleaned))

                    (vector? node) (mapv rewrite node)
                    (instance? java.util.regex.Pattern node) (.pattern ^java.util.regex.Pattern node)
                    (keyword? node) (name node)
                    :else node))
        root (rewrite schema-map)]
    (cond-> root
      (seq @collected) (assoc "$defs" @collected))))

(defn- sort-keys-deep
  [node]
  (walk/postwalk
   (fn [x]
     (if (map? x)
       (into (sorted-map-by (fn [a b] (compare (str a) (str b)))) x)
       x))
   node))

(defn- assert-no-remote-id!
  [node path]
  (cond
    (map? node)
    (doseq [[k v] node]
      (when (and (= (if (keyword? k) (name k) (str k)) "$id")
                 (string? v)
                 (re-find #"^https?://" v))
        (throw (ex-info "Exported JSON Schema must not contain a remote $id URL"
                        {:path (conj path k)
                         :$id v})))
      (assert-no-remote-id! v (conj path k)))

    (sequential? node)
    (doseq [[idx v] (map-indexed vector node)]
      (assert-no-remote-id! v (conj path idx)))))

(def ^:private anchor-hashes-dependent-required
  {"container_exact_sha256" ["container_norm_sha256"]
   "container_norm_sha256" ["container_exact_sha256"]})

(defn- references-ref?
  [node ref-uri]
  (cond
    (map? node) (or (= ref-uri (get node "$ref"))
                    (boolean (some #(references-ref? % ref-uri) (vals node))))
    (sequential? node) (boolean (some #(references-ref? % ref-uri) node))
    :else false))

(defn- add-anchor-hash-dependent-required
  [schema-key doc]
  (cond
    (= schema-key :citena/AnchorHashes)
    (assoc doc "dependentRequired" anchor-hashes-dependent-required)

    (contains? (get doc "$defs") "citena.AnchorHashes")
    (assoc-in doc ["$defs" "citena.AnchorHashes" "dependentRequired"]
              anchor-hashes-dependent-required)

    :else doc))

(defn- transform-root-schema
  [schema-key definitions draft defs-path]
  (let [compiled (schema-for schema-key definitions)
        raw (json-schema/transform compiled {::json-schema/definitions-path defs-path})
        normalized (collect-and-normalize-defs raw defs-path)
        ;; Unwrap non-recursive self-ref root so the top-level document carries
        ;; the object schema directly alongside `$defs` and `$schema`.
        top-ref (get normalized "$ref")
        defs (get normalized "$defs")
        unwrapped (if (and top-ref
                           (= 1 (count (dissoc normalized "$defs")))
                           (string/starts-with? top-ref defs-path))
                    (let [def-name (subs top-ref (count defs-path))
                          target (get defs def-name)
                          remaining-defs (dissoc defs def-name)]
                      (if (and (map? target)
                               (not (references-ref? defs top-ref)))
                        (cond-> target
                          (seq remaining-defs) (assoc "$defs" remaining-defs))
                        normalized))
                    normalized)
        with-constraints (add-anchor-hash-dependent-required schema-key unwrapped)
        with-draft (assoc with-constraints "$schema" draft)
        sorted (sort-keys-deep with-draft)]
    (assert-no-remote-id! sorted [])
    sorted))

(defn export-json-schemas
  "Exports canonical offline Draft 2020-12 JSON Schemas as a sorted map of
  `{\"<name>.schema.json\" \"<pretty JSON with trailing newline>\"}`."
  ([]
   (export-json-schemas {}))
  ([{:keys [registry exports]
     :or {registry core-definitions}}]
   (let [schema-cfg (defaults/section :schema)
         draft (:draft schema-cfg)
         defs-path (:definitions_path schema-cfg)
         export-names (or (keys exports) (:exported_schemas schema-cfg))
         export-map (or exports (select-keys default-export-roots export-names))]
     (into (sorted-map)
           (map (fn [[base-name schema-key]]
                  (let [schema-doc (transform-root-schema schema-key registry draft defs-path)
                        rendered (str (json/generate-string schema-doc {:pretty true}) "\n")]
                    [(str base-name ".schema.json") rendered])))
           export-map))))

(defn write-json-schemas!
  "Thin effectful shell writing exported Draft 2020-12 JSON Schemas into
  `out-dir`."
  ([out-dir]
   (write-json-schemas! out-dir {}))
  ([out-dir opts]
   (let [dir (io/file out-dir)
         schemas (export-json-schemas opts)]
     (.mkdirs dir)
     (doseq [[filename content] schemas]
       (spit (io/file dir filename) content))
     (vec (keys schemas)))))

(defn -main
  "CLI helper supporting `export <out-dir>` for schema generation and parity
  checks."
  [& args]
  (let [[cmd out-dir] args]
    (if (and (= "export" cmd) (some? out-dir))
      (do
        (write-json-schemas! out-dir)
        (shutdown-agents))
      (do
        (binding [*out* *err*]
          (println "Usage: clojure -M -m citena.schema export <out-dir>"))
        (System/exit 1)))))
