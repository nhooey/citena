(ns citena.schema
  "Authoritative closed Malli schemas, extensible domain registry seam, and
  offline Draft 2020-12 JSON Schema exporter for citena."
  (:require
   [cheshire.core :as json]
   [citena.defaults :as defaults]
   [citena.html :as html]
   [citena.result :as result]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [clojure.walk :as walk]
   [malli.core :as m]
   [malli.error :as me]
   [malli.json-schema :as json-schema]
   [malli.registry :as mr]
   [malli.transform :as mt]))

(def rfc6901-pointer-re
  "Regular expression matching an empty string or valid RFC 6901 JSON Pointer."
  #"^(?:|/(?:[^~]|~[01])*)$")

(def ^:private non-empty-string
  [:string {:min 1}])

(def ^:private non-negative-int
  [:int {:min 0}])

(def ^:private positive-int
  [:int {:min 1}])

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

(def ^:private witness-kind-enum
  [:enum :git_span :git_blob :github_issue :github_pr :github_pr_comment
   :ci_run :code_experiment :web_doc :local_file :local_cli :experiment :bibliographic])

(def ^:private policy-entries
  [[:outer_churn {:optional true} [:ref :citena/OuterChurnPolicy]]
   [:html_exclude {:optional true} [:vector non-empty-string]]
   [:html_exclude_extra {:optional true} [:vector non-empty-string]]
   [:ignore_spans {:optional true} [:vector {:min 1} [:ref :citena/IgnoreSpan]]]])

(def ^:private span-common-entries
  [[:match_mode [:ref :citena/MatchMode]]
   [:prefix {:optional true} :string]
   [:suffix {:optional true} :string]
   [:occurrence {:optional true} positive-int]])

(def ^:private anchor-overlay-entries
  [[:path {:optional true} non-empty-string]
   [:output_scope {:optional true} [:ref :citena/OutputScope]]
   [:container {:optional true} [:ref :citena/Container]]
   [:span {:optional true} [:ref :citena/SpanSelector]]])

(def ^:private citation-head-entries
  (into [[:source_id non-empty-string]
         [:mode [:ref :citena/Mode]]
         [:verification_status {:optional true} [:ref :citena/VerificationStatus]]]
        (concat anchor-overlay-entries
                [[:hashes {:optional true} [:ref :citena/AnchorHashes]]
                 [:check_policy {:optional true} [:ref :citena/CheckPolicy]]])))

(def ^:private citation-tail-entries
  [[:origin {:optional true} [:ref :citena/Origin]]
   [:disposition {:optional true} [:ref :citena/Disposition]]
   [:reasons {:optional true} [:ref :citena/Reasons]]
   [:traces_to {:optional true} [:vector non-empty-string]]
   [:release_range {:optional true} [:ref :citena/ReleaseRange]]
   [:notes {:optional true} :string]])

(def ^:private witness-metadata-entries
  [[:work_id {:optional true} non-empty-string]
   [:provider {:optional true} non-empty-string]
   [:presentation_url {:optional true} non-empty-string]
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

(defn- indexed-container
  ([kind]
   (indexed-container kind nil))
  ([kind extra-entries]
   (into [:map {:closed true}
          [:kind [:= kind]]
          [:heading_path {:optional true} [:vector non-empty-string]]]
         (concat extra-entries
                 [[:index non-negative-int]
                  [:occurrence {:optional true} positive-int]]))))

(defn- count-map
  [ks]
  (into [:map {:closed true}]
        (map (fn [k] [k non-negative-int]))
        ks))

(def ir-common-node-entries
  "Shared Malli `:map` entry vectors present on every IR node schema."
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
   :citena/OuterChurnPolicy [:enum :report :suppress]

   :citena/IgnoreSpan
   [:map {:closed true}
    [:start non-empty-string]
    [:end non-empty-string]
    [:max_chars {:optional true} positive-int]]

   :citena/CheckPolicy
   (into [:map {:closed true}] policy-entries)

   :citena/SourceProfile
   (into [:map {:closed true}
          [:extends {:optional true} non-empty-string]]
         policy-entries)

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

   :citena/AttestationTier [:enum :ci_signed :ci_logged :local_reproducible :local_claimed]

   :citena/CiSignedAttestation
   [:map {:closed true}
    [:tier [:= :ci_signed]]
    [:run_url non-empty-string]
    [:workflow non-empty-string]
    [:commit [:ref :citena/GitRev]]
    [:oidc_issuer {:optional true} non-empty-string]
    [:slsa_provenance_sha256 {:optional true} [:ref :citena/Sha256]]
    [:artifact_sha256 {:optional true} [:ref :citena/Sha256]]
    [:job_name {:optional true} non-empty-string]
    [:observed_at {:optional true} [:ref :citena/Iso8601]]]

   :citena/CiLoggedAttestation
   [:map {:closed true}
    [:tier [:= :ci_logged]]
    [:run_url non-empty-string]
    [:workflow non-empty-string]
    [:commit [:ref :citena/GitRev]]
    [:job_name {:optional true} non-empty-string]
    [:observed_at {:optional true} [:ref :citena/Iso8601]]]

   :citena/LocalReproducibleAttestation
   [:map {:closed true}
    [:tier [:= :local_reproducible]]
    [:repo non-empty-string]
    [:rev [:ref :citena/GitRev]]
    [:env_lock_sha256 [:ref :citena/Sha256]]
    [:command [:vector {:min 1} non-empty-string]]
    [:stdout_sha256 [:ref :citena/Sha256]]
    [:stderr_sha256 {:optional true} [:ref :citena/Sha256]]
    [:observed_at {:optional true} [:ref :citena/Iso8601]]]

   :citena/LocalClaimedAttestation
   [:map {:closed true}
    [:tier [:= :local_claimed]]
    [:observed_at [:ref :citena/Iso8601]]
    [:command {:optional true} [:vector {:min 1} non-empty-string]]
    [:host_note {:optional true} non-empty-string]]

   :citena/Attestation
   [:multi {:dispatch :tier}
    [:ci_signed [:ref :citena/CiSignedAttestation]]
    [:ci_logged [:ref :citena/CiLoggedAttestation]]
    [:local_reproducible [:ref :citena/LocalReproducibleAttestation]]
    [:local_claimed [:ref :citena/LocalClaimedAttestation]]]

   :citena/CodeRef
   [:map {:closed true}
    [:source_id non-empty-string]
    [:rev {:optional true} [:ref :citena/GitRev]]
    [:path {:optional true} non-empty-string]
    [:hashes {:optional true} [:ref :citena/AnchorHashes]]]

   :citena/CodeRefStatus
   [:map {:closed true}
    [:source_id non-empty-string]
    [:status [:enum :fresh :stale :missing]]
    [:reason [:enum :unchanged :rev-mismatch :hash-mismatch :source-drifted :missing-source :missing-file]]
    [:pinned_rev {:optional true} [:ref :citena/GitRev]]
    [:observed_rev {:optional true} [:ref :citena/GitRev]]
    [:pinned_file_sha256 {:optional true} [:ref :citena/Sha256]]
    [:observed_file_sha256 {:optional true} [:ref :citena/Sha256]]
    [:message {:optional true} :string]]

   :citena/ProviderFormat [:enum :markdown :json :html :cli]

   :citena/ProviderProjection
   [:map {:closed true}
    [:kind [:enum :raw :json_pointer :html_element :heading_section :output_scope]]
    [:pointer {:optional true} [:re {:error/message "must be an empty string or RFC 6901 JSON Pointer starting with /"}
                                rfc6901-pointer-re]]
    [:selector {:optional true} non-empty-string]
    [:exclude {:optional true} [:vector non-empty-string]]
    [:inner_format {:optional true} [:ref :citena/ProviderFormat]]]

   :citena/ProviderDescriptor
   [:map {:closed true}
    [:witness_kind witness-kind-enum]
    [:format [:ref :citena/ProviderFormat]]
    [:projection {:optional true} [:ref :citena/ProviderProjection]]
    [:presentation_url_template {:optional true} non-empty-string]
    [:attestation_fields {:optional true} [:vector non-empty-string]]
    [:description {:optional true} :string]]

   :citena/RouteLayer [:enum :shipped :user :project]
   :citena/RouteScheme [:enum :https :http]

   :citena/RouteRule
   [:map {:closed true}
    [:schemes {:optional true} [:vector {:min 1} [:ref :citena/RouteScheme]]]
    [:host non-empty-string]
    [:path non-empty-string]
    [:query {:optional true} [:map-of non-empty-string non-empty-string]]
    [:provider non-empty-string]
    [:witness_kind {:optional true} witness-kind-enum]
    [:target {:optional true} [:map-of non-empty-string :string]]
    [:private {:optional true} :boolean]
    [:layer {:optional true} [:ref :citena/RouteLayer]]
    [:description {:optional true} :string]]

   :citena/RouteTable
   [:map {:closed true}
    [:schema_version {:optional true} [:= 1]]
    [:routes [:map-of non-empty-string [:ref :citena/RouteRule]]]]

   :citena/GitSpanWitness
   (closed-witness :git_span
                   [[:repo non-empty-string]
                    [:rev [:ref :citena/GitRev]]
                    [:path non-empty-string]
                    [:accessed_at {:optional true} [:ref :citena/Iso8601]]])

   :citena/GitBlobWitness
   (closed-witness :git_blob
                   [[:repo non-empty-string]
                    [:rev [:ref :citena/GitRev]]
                    [:path non-empty-string]
                    [:blob_sha {:optional true} non-empty-string]
                    [:snapshot_sha256 {:optional true} [:ref :citena/Sha256]]
                    [:accessed_at {:optional true} [:ref :citena/Iso8601]]])

   :citena/GithubIssueWitness
   (closed-witness :github_issue
                   [[:repo non-empty-string]
                    [:number positive-int]
                    [:api_url {:optional true} non-empty-string]
                    [:snapshot_sha256 {:optional true} [:ref :citena/Sha256]]
                    [:retrieved_at {:optional true} [:ref :citena/Iso8601]]
                    [:etag {:optional true} non-empty-string]])

   :citena/GithubPrWitness
   (closed-witness :github_pr
                   [[:repo non-empty-string]
                    [:number positive-int]
                    [:head_rev {:optional true} [:ref :citena/GitRev]]
                    [:base_rev {:optional true} [:ref :citena/GitRev]]
                    [:api_url {:optional true} non-empty-string]
                    [:snapshot_sha256 {:optional true} [:ref :citena/Sha256]]
                    [:retrieved_at {:optional true} [:ref :citena/Iso8601]]
                    [:etag {:optional true} non-empty-string]])

   :citena/GithubPrCommentWitness
   (closed-witness :github_pr_comment
                   [[:repo non-empty-string]
                    [:number positive-int]
                    [:comment_id [:or positive-int non-empty-string]]
                    [:api_url {:optional true} non-empty-string]
                    [:snapshot_sha256 {:optional true} [:ref :citena/Sha256]]
                    [:retrieved_at {:optional true} [:ref :citena/Iso8601]]
                    [:etag {:optional true} non-empty-string]])

   :citena/CiRunWitness
   (closed-witness :ci_run
                   [[:repo non-empty-string]
                    [:run_id [:or positive-int non-empty-string]]
                    [:workflow {:optional true} non-empty-string]
                    [:commit {:optional true} [:ref :citena/GitRev]]
                    [:job_name {:optional true} non-empty-string]
                    [:api_url {:optional true} non-empty-string]
                    [:snapshot_sha256 {:optional true} [:ref :citena/Sha256]]
                    [:observed_at {:optional true} [:ref :citena/Iso8601]]
                    [:attestation {:optional true} [:ref :citena/Attestation]]
                    [:code_ref {:optional true} [:ref :citena/CodeRef]]])

   :citena/CodeExperimentWitness
   (closed-witness :code_experiment
                   [[:experiment_id non-empty-string]
                    [:observed_at [:ref :citena/Iso8601]]
                    [:command {:optional true} [:vector {:min 1} non-empty-string]]
                    [:protocol {:optional true} non-empty-string]
                    [:harness {:optional true} non-empty-string]
                    [:model {:optional true} non-empty-string]
                    [:snapshot_sha256 {:optional true} [:ref :citena/Sha256]]
                    [:artifact_hashes {:optional true} [:map-of non-empty-string [:ref :citena/Sha256]]]
                    [:details {:optional true} [:map]]
                    [:attestation {:optional true} [:ref :citena/Attestation]]
                    [:code_ref {:optional true} [:ref :citena/CodeRef]]])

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

   :citena/ColumnsOutputScope
   [:map {:closed true}
    [:kind [:= :columns]]
    [:delimiter [:or [:= :whitespace] [:string {:min 1 :max 1}]]]
    [:columns [:vector {:min 1} [:or [:int {:min 1}] non-empty-string]]]
    [:header_row {:optional true} [:or :boolean [:int {:min 1}]]]
    [:key_column {:optional true} [:or [:int {:min 1}] non-empty-string]]
    [:row_key {:optional true} non-empty-string]
    [:join {:optional true} [:enum :space :tab]]]

   :citena/JsonPointerOutputScope
   [:map {:closed true}
    [:kind [:= :json_pointer]]
    [:pointer [:re {:error/message "must be an empty string or RFC 6901 JSON Pointer starting with /"}
               rfc6901-pointer-re]]]

   :citena/BorderSectionOutputScope
   [:map {:closed true}
    [:kind [:= :border_section]]
    [:start non-empty-string]
    [:end non-empty-string]
    [:prefix {:optional true} :string]
    [:suffix {:optional true} :string]
    [:occurrence {:optional true} [:int {:min 1}]]]

   :citena/OutputScope
   [:multi {:dispatch :kind}
    [:columns [:ref :citena/ColumnsOutputScope]]
    [:json_pointer [:ref :citena/JsonPointerOutputScope]]
    [:border_section [:ref :citena/BorderSectionOutputScope]]]

   :citena/LocalCliWitness
   (closed-witness :local_cli
                   [[:command [:vector {:min 1} non-empty-string]]
                    [:tool {:optional true} non-empty-string]
                    [:version {:optional true} non-empty-string]
                    [:observed_at {:optional true} [:ref :citena/Iso8601]]
                    [:exit_code {:optional true} :int]
                    [:snapshot_sha256 {:optional true} [:ref :citena/Sha256]]
                    [:stderr_sha256 {:optional true} [:ref :citena/Sha256]]
                    [:output_scope {:optional true} [:ref :citena/OutputScope]]
                    [:attestation {:optional true} [:ref :citena/Attestation]]
                    [:code_ref {:optional true} [:ref :citena/CodeRef]]])

   :citena/ExperimentWitness
   (closed-witness :experiment
                   [[:experiment_id non-empty-string]
                    [:observed_at [:ref :citena/Iso8601]]
                    [:protocol {:optional true} non-empty-string]
                    [:harness {:optional true} non-empty-string]
                    [:model {:optional true} non-empty-string]
                    [:artifact_hashes {:optional true} [:map-of non-empty-string [:ref :citena/Sha256]]]
                    [:details {:optional true} [:map]]
                    [:attestation {:optional true} [:ref :citena/Attestation]]
                    [:code_ref {:optional true} [:ref :citena/CodeRef]]])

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
    [:git_blob [:ref :citena/GitBlobWitness]]
    [:github_issue [:ref :citena/GithubIssueWitness]]
    [:github_pr [:ref :citena/GithubPrWitness]]
    [:github_pr_comment [:ref :citena/GithubPrCommentWitness]]
    [:ci_run [:ref :citena/CiRunWitness]]
    [:code_experiment [:ref :citena/CodeExperimentWitness]]
    [:web_doc [:ref :citena/WebDocWitness]]
    [:local_file [:ref :citena/LocalFileWitness]]
    [:local_cli [:ref :citena/LocalCliWitness]]
    [:experiment [:ref :citena/ExperimentWitness]]
    [:bibliographic [:ref :citena/BibliographicWitness]]]

   :citena/HeadingSectionContainer
   [:map {:closed true}
    [:kind [:= :heading_section]]
    [:heading_path [:vector {:min 1} non-empty-string]]
    [:occurrence {:optional true} positive-int]]

   :citena/ParagraphContainer (indexed-container :paragraph)
   :citena/ListItemContainer (indexed-container :list_item)
   :citena/BlockquoteContainer (indexed-container :blockquote)
   :citena/FencedCodeContainer (indexed-container :fenced_code [[:lang {:optional true} :string]])
   :citena/TableContainer (indexed-container :table)

   :citena/CodeFormContainer
   [:map {:closed true}
    [:kind [:= :code_form]]
    [:language non-empty-string]
    [:node_type non-empty-string]
    [:symbol_path [:vector {:min 1} non-empty-string]]
    [:occurrence {:optional true} positive-int]]

   :citena/HtmlElementContainer
   [:map {:closed true}
    [:kind [:= :html_element]]
    [:selector non-empty-string]
    [:exclude {:optional true} [:vector {:min 1} non-empty-string]]
    [:inherit_exclude {:optional true} :boolean]
    [:occurrence {:optional true} positive-int]]

   :citena/JsonPointerContainer
   [:map {:closed true}
    [:kind [:= :json_pointer]]
    [:pointer [:re {:error/message "must be an empty string or RFC 6901 JSON Pointer starting with /"}
               rfc6901-pointer-re]]]

   :citena/Container
   [:multi {:dispatch :kind}
    [:heading_section [:ref :citena/HeadingSectionContainer]]
    [:paragraph [:ref :citena/ParagraphContainer]]
    [:list_item [:ref :citena/ListItemContainer]]
    [:blockquote [:ref :citena/BlockquoteContainer]]
    [:fenced_code [:ref :citena/FencedCodeContainer]]
    [:table [:ref :citena/TableContainer]]
    [:code_form [:ref :citena/CodeFormContainer]]
    [:html_element [:ref :citena/HtmlElementContainer]]
    [:json_pointer [:ref :citena/JsonPointerContainer]]]

   :citena/ExactSpan
   (into [:map {:closed true}
          [:exact non-empty-string]]
         span-common-entries)

   :citena/BorderSpan
   (into [:map {:closed true}
          [:start non-empty-string]
          [:end non-empty-string]]
         span-common-entries)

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
   (into [:map {:closed true}
          [:source_id non-empty-string]]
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
    [:traces_to {:optional true} [:vector non-empty-string]]
    [:reasons {:optional true} [:ref :citena/Reasons]]
    [:rejected_alternatives {:optional true} [:vector [:ref :citena/RejectedAlternative]]]
    [:release_range {:optional true} [:ref :citena/ReleaseRange]]]

   :citena/SourceEntry
   (into [:map {:closed true}
          [:witness [:ref :citena/Witness]]]
         (concat anchor-overlay-entries
                 [[:hashes {:optional true} [:ref :citena/AnchorHashes]]
                  [:profile {:optional true} non-empty-string]
                  [:check_policy {:optional true} [:ref :citena/CheckPolicy]]
                  [:tags {:optional true} [:vector non-empty-string]]
                  [:notes {:optional true} :string]]))

   :citena/SourcesCatalog
   [:map {:closed true}
    [:schema_version [:= 1]]
    [:works {:optional true} [:map-of non-empty-string [:ref :citena/Work]]]
    [:profiles {:optional true} [:map-of non-empty-string [:ref :citena/SourceProfile]]]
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
   :citena/DriftReason [:enum :unchanged :ambient-edit :outer-churn-suppressed
                        :rewrap-only :semantic-edit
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
    [:kind witness-kind-enum]
    [:provider {:optional true} non-empty-string]
    [:presentation_url {:optional true} non-empty-string]
    [:attestation_tier {:optional true} [:ref :citena/AttestationTier]]
    [:path {:optional true} non-empty-string]
    [:visibility {:optional true} visibility-schema]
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
    [:citation_id {:optional true} non-empty-string]
    [:source_id non-empty-string]
    [:path {:optional true} non-empty-string]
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
   (conj (count-map [:total :fresh :suppressed_outer_churn :ambient-update
                     :context-drift :quote-drift :unanchored :failed
                     :rejected_alerts :watch_gaps])
         [:stale_code_refs {:optional true} non-negative-int])

   :citena/DriftReport
   [:map {:closed true}
    [:schema_version [:= 1]]
    [:strict :boolean]
    [:summary [:ref :citena/DriftSummary]]
    [:stats [:ref :citena/DriftStats]]
    [:results [:vector [:ref :citena/DriftItem]]]
    [:watch_gaps [:vector [:ref :citena/WatchGap]]]]

   :citena/SnapshotVerdict
   [:enum :identical :outer-churn-only :kernel-changed]

   :citena/SnapshotCheckReport
   [:map {:closed true}
    [:schema_version [:= 1]]
    [:source_id non-empty-string]
    [:path {:optional true} non-empty-string]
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
    [:citations_checked [:int {:min 0}]]
    [:affected_citation_ids [:vector non-empty-string]]
    [:message {:optional true} :string]
    [:stats [:ref :citena/DriftStats]]
    [:results [:vector [:ref :citena/DriftItem]]]
    [:witness {:optional true} [:ref :citena/DriftWitness]]
    [:redacted {:optional true} :boolean]]

   :citena/Ledger
   [:map {:closed true}
    [:schema_version [:= 1]]
    [:ledger_id {:optional true} non-empty-string]
    [:description {:optional true} :string]
    [:entries [:vector [:ref :citena/ObservationEntry]]]]

   :citena/IrCitation
   (into [:map {:closed true}
          [:id {:optional true} non-empty-string]
          [:citation_id {:optional true} non-empty-string]]
         (concat citation-head-entries
                 [[:quote {:optional true} :string]]
                 citation-tail-entries))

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
    [:counts (count-map [:original :derived :untraced])]]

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
   (count-map [:total :confirmed :changed :inconclusive
               :expired :hash_drifted :hash_missing :release_triggered])

   :citena/LedgerProvenanceEntry
   [:map {:closed true}
    [:ledger_id {:optional true} non-empty-string]
    [:as_of {:optional true} [:ref :citena/Iso8601]]
    [:summary [:ref :citena/LedgerSummary]]]

   :citena/PolicySeverity [:enum :error :warning :info]

   :citena/PolicyFinding
   [:map {:closed true}
    [:code :qualified-keyword]
    [:severity [:ref :citena/PolicySeverity]]
    [:message non-empty-string]
    [:path {:optional true} [:vector [:or :keyword non-empty-string non-negative-int]]]
    [:details {:optional true} [:map]]
    [:redacted {:optional true} :boolean]]

   :citena/PolicyConfig
   [:map {:closed true}
    [:require_public {:optional true} :boolean]
    [:min_attestation {:optional true} [:maybe [:ref :citena/AttestationTier]]]
    [:forbid_unused_witnesses {:optional true} :boolean]]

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
   "policy" :citena/PolicyConfig
   "provenance" :citena/ProvenanceReport
   "routes" :citena/RouteTable
   "snapshot-check" :citena/SnapshotCheckReport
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
  "Compiles the Malli schema for registry keyword `schema-or-key` (resolved via
  `[:ref schema-or-key]`) or an inline Malli schema vector against
  `definitions` (defaulting to `base-registry`)."
  ([schema-or-key]
   (schema-for schema-or-key core-definitions))
  ([schema-or-key definitions]
   (let [form (if (keyword? schema-or-key) [:ref schema-or-key] schema-or-key)]
     (m/schema form {:registry (malli-registry definitions)}))))

(defn- keywordize-keys-deep
  [x]
  (cond
    (map? x)
    (-> x
        (update-keys #(if (string? %) (keyword %) %))
        (update-vals keywordize-keys-deep))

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

(defn- check-entry-invariants
  [path entry {:keys [hashes-mode check-witness-scope? check-policy?]}]
  (concat
   (case hashes-mode
     :always-container (check-container-hash-pair path (:container entry) (:hashes entry))
     :container (when (contains? entry :hashes)
                  (check-container-hash-pair path (:container entry) (:hashes entry)))
     :overlay (when (contains? entry :hashes)
                (check-overlay-hash-pair path (:container entry) (:hashes entry)))
     nil)
   (when (contains? entry :output_scope)
     (check-output-scope (conj path :output_scope) (:output_scope entry)))
   (when (and check-witness-scope? (contains? (:witness entry) :output_scope))
     (check-output-scope (conj path :witness :output_scope)
                         (get-in entry [:witness :output_scope])))
   (when (and check-witness-scope? (contains? (:witness entry) :attestation))
     (check-attestation (conj path :witness :attestation)
                        (get-in entry [:witness :attestation])))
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

(defn- invariant-errors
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

    (:citena/LocalCliWitness :citena/CiRunWitness :citena/CodeExperimentWitness :citena/ExperimentWitness :citena/Witness)
    (vec (concat
          (when (contains? value :output_scope)
            (check-output-scope [:output_scope] (:output_scope value)))
          (when (contains? value :attestation)
            (check-attestation [:attestation] (:attestation value)))))

    :citena/Anchor
    (vec (concat (when (and (not (contains? value :span))
                            (not (contains? value :output_scope)))
                   [(result/error :schema/missing-span
                                  "Anchor must specify :span or :output_scope"
                                  [:span])])
                 (check-entry-invariants [] value {:hashes-mode :always-container})))

    :citena/SourceEntry
    (vec (check-entry-invariants [] value {:hashes-mode :container
                                           :check-witness-scope? true
                                           :check-policy? true}))

    :citena/SourcesCatalog
    (vec (concat
          (mapcat (fn [[profile-id profile]]
                    (check-policy-selectors [:profiles profile-id] profile))
                  (:profiles value))
          (mapcat (fn [[source-id entry]]
                    (check-entry-invariants [:sources source-id] entry
                                            {:hashes-mode :container
                                             :check-witness-scope? true
                                             :check-policy? true}))
                  (:sources value))))

    (:citena/Citation :citena/IrCitation)
    (vec (check-entry-invariants [] value {:hashes-mode :overlay
                                           :check-policy? true}))

    :citena/CitationsManifest
    (vec (check-indexed-entries [:citations] (:citations value) {:hashes-mode :overlay
                                                                 :check-policy? true}))

    :citena/IrDocument
    (vec (concat (check-indexed-entries [:citations] (:citations value) {:check-policy? true})
                 (check-ir-nodes-invariants (:nodes value) [:nodes])))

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
  "Validates `value` against registry keyword or inline Malli schema
  `schema-or-key` (plus cross-field anchor invariants for registry keywords),
  returning a `citena.result` envelope."
  ([schema-or-key value]
   (validate schema-or-key value {}))
  ([schema-or-key value {:keys [registry] :or {registry core-definitions}}]
   (let [compiled (schema-for schema-or-key registry)]
     (if-let [explanation (m/explain compiled value)]
       (result/errors (explain->errors explanation))
       (let [inv-errs (if (keyword? schema-or-key)
                        (invariant-errors schema-or-key value)
                        [])]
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

(def ^:private schema-dependent-required
  {"citena.AnchorHashes"
   {"container_exact_sha256" ["container_norm_sha256"]
    "container_norm_sha256" ["container_exact_sha256"]}
   "citena.ColumnsOutputScope"
   {"key_column" ["row_key"]
    "row_key" ["key_column"]}})

(defn- json-nodes
  [node]
  (tree-seq #(or (map? %) (sequential? %))
            #(if (map? %) (vals %) %)
            node))

(defn- references-ref?
  [node ref-uri]
  (boolean (some #(and (map? %) (= ref-uri (get % "$ref")))
                 (json-nodes node))))

(defn- apply-dependent-required-to-defs
  [defs]
  (reduce-kv (fn [acc def-name dep-req]
               (if (contains? acc def-name)
                 (assoc-in acc [def-name "dependentRequired"] dep-req)
                 acc))
             defs
             schema-dependent-required))

(defn- add-schema-dependent-required
  [schema-key doc]
  (let [root-name (ref-key->def-name schema-key)
        with-root (if-let [dep-req (get schema-dependent-required root-name)]
                    (assoc doc "dependentRequired" dep-req)
                    doc)]
    (if (map? (get with-root "$defs"))
      (update with-root "$defs" apply-dependent-required-to-defs)
      with-root)))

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
        with-constraints (add-schema-dependent-required schema-key unwrapped)
        with-draft (assoc with-constraints "$schema" draft)
        sorted (sort-keys-deep with-draft)]
    (assert-no-remote-id! sorted [])
    sorted))

(defn- collect-all-defs
  "Builds the complete sorted map of Draft 2020-12 `$defs` entries for every
  schema key in `definitions`."
  [definitions defs-path]
  (let [collected
        (reduce (fn [acc schema-key]
                  (let [compiled (schema-for schema-key definitions)
                        raw (json-schema/transform compiled {::json-schema/definitions-path defs-path})
                        normalized (collect-and-normalize-defs raw defs-path)
                        def-name (ref-key->def-name schema-key)
                        defs (get normalized "$defs")]
                    (cond
                      (and (map? defs) (contains? defs def-name))
                      (merge acc defs)

                      (map? defs)
                      (assoc (merge acc defs) def-name (dissoc normalized "$defs"))

                      :else
                      (assoc acc def-name normalized))))
                {}
                (sort-by ref-key->def-name (keys definitions)))]
    (apply-dependent-required-to-defs collected)))

(defn- export-defs-schema-doc
  [definitions draft defs-path]
  (let [all-defs (collect-all-defs definitions defs-path)
        doc {"$schema" draft
             "$id" "urn:citena:schema:defs"
             "title" "citena shared schema definitions"
             "$defs" all-defs}
        sorted (sort-keys-deep doc)]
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
         default-roots (assoc default-export-roots "defs" :citena/Defs)
         pairs (or exports
                   (keep (fn [base-name]
                           (when-let [schema-key (get default-roots base-name)]
                             [base-name schema-key]))
                         (:exported_schemas schema-cfg)))]
     (into (sorted-map)
           (map (fn [[base-name schema-key]]
                  (let [schema-doc (if (= :citena/Defs schema-key)
                                     (export-defs-schema-doc registry draft defs-path)
                                     (transform-root-schema schema-key registry draft defs-path))]
                    [(str base-name ".schema.json")
                     (str (json/generate-string schema-doc {:pretty true}) "\n")])))
           pairs))))

(def ^:private citena-urn-re
  #"^urn:citena:schema:([A-Za-z0-9._-]+)(?:#/\$defs/([A-Za-z0-9._-]+))?$")

(defn- stringify-json-keys
  [node]
  (cond
    (map? node)
    (-> node
        (update-keys (fn [k]
                       (cond
                         (string? k) k
                         (keyword? k) (if (namespace k)
                                        (str (namespace k) "/" (name k))
                                        (name k))
                         :else (str k))))
        (update-vals stringify-json-keys))

    (sequential? node) (mapv stringify-json-keys node)
    :else node))

(def ^:private offline-urn-id-re
  #"^urn:[A-Za-z0-9][A-Za-z0-9-]{0,31}:[^\s#]+$")

(def ^:private schema-map-dict-keys
  #{"properties" "patternProperties" "$defs" "dependentSchemas"})

(def ^:private non-schema-value-keys
  #{"dependentRequired" "const" "enum" "examples" "default" "required"})

(defn- valid-offline-id?
  [s]
  (and (string? s)
       (boolean (re-matches offline-urn-id-re s))
       (not (string/includes? s "/nix/store"))))

(defn- collect-local-def-refs
  "Returns a set of def-names referenced via `#/$defs/<name>` inside `node`."
  [node defs-path]
  (into #{}
        (keep (fn [x]
                (when (map? x)
                  (when-let [r (get x "$ref")]
                    (when (and (string? r) (string/starts-with? r defs-path))
                      (subs r (count defs-path)))))))
        (json-nodes node)))

(defn- build-export-def-index
  [registry draft defs-path all-defs]
  (let [manifest-entries
        (into {}
              (map (fn [[base-name schema-key]]
                     (let [doc (transform-root-schema schema-key registry draft defs-path)
                           root-def (ref-key->def-name schema-key)
                           def-names (conj (set (keys (get doc "$defs"))) root-def)]
                       [base-name {:root-def root-def
                                   :defs def-names}])))
              default-export-roots)]
    (assoc manifest-entries "defs" {:root-def nil
                                    :defs (set (keys all-defs))})))

(defn- resolve-citena-urn
  [urn export-index path]
  (if-let [[_ schema-name def-name] (re-matches citena-urn-re urn)]
    (if-let [{:keys [root-def defs]} (get export-index schema-name)]
      (cond
        (some? def-name)
        (if (contains? defs def-name)
          (result/ok def-name)
          (result/err :schema/unknown-urn
                      (str "Unknown definition " def-name " in citena schema " schema-name ": " urn)
                      path))

        (some? root-def)
        (result/ok root-def)

        :else
        (result/err :schema/unknown-urn
                    (str "Schema catalog URN requires a #/$defs/<Def> fragment: " urn)
                    path))
      (result/err :schema/unknown-urn
                  (str "Unknown citena schema name in URN: " urn)
                  path))
    (result/err :schema/unknown-urn
                (str "Malformed or unknown citena schema URN: " urn)
                path)))

(defn- scan-consumer-schema
  "Walks `node` validating `$id`, `$ref`, `$defs`, and legacy `definitions` on
  schema objects (without misclassifying user property names under
  `properties`/`$defs`), and collecting resolved URN targets partitioned by
  whether each URN appears directly inside an `allOf` array."
  [node export-index]
  (let [errors (atom [])
        direct-targets (atom #{})
        allof-targets (atom #{})
        urn->def (atom {})
        err! (fn [code msg p]
               (swap! errors conj (result/error code msg p)))
        scan
        (fn scan [x path in-allof-item?]
          (cond
            (map? x)
            (do
              (when (contains? x "definitions")
                (err! :schema/legacy-definitions
                      "Legacy Draft-07 'definitions' keyword is forbidden; use Draft 2020-12 '$defs'"
                      (conj path "definitions")))
              (when (and (contains? x "$defs") (not (map? (get x "$defs"))))
                (err! :schema/invalid-input
                      "Consumer schema '$defs' must be a JSON object map"
                      (conj path "$defs")))
              (when (contains? x "$id")
                (let [id-val (get x "$id")]
                  (cond
                    (not (string? id-val))
                    (err! :schema/invalid-input "Consumer schema $id must be a string" (conj path "$id"))

                    (not (valid-offline-id? id-val))
                    (err! :schema/remote-id
                          (str "Consumer schema $id must be an offline urn: identifier without remote or filesystem paths: "
                               id-val)
                          (conj path "$id")))))
              (when (contains? x "$ref")
                (let [ref-val (get x "$ref")]
                  (cond
                    (not (string? ref-val))
                    (err! :schema/invalid-input "Consumer schema $ref must be a string" (conj path "$ref"))

                    (string/starts-with? ref-val "#/definitions/")
                    (err! :schema/legacy-definitions
                          (str "Legacy #/definitions/ $ref is forbidden; use #/$defs/: " ref-val)
                          (conj path "$ref"))

                    (string/starts-with? ref-val "#")
                    nil

                    (string/starts-with? ref-val "urn:citena:")
                    (let [res (resolve-citena-urn ref-val export-index (conj path "$ref"))]
                      (if (result/err? res)
                        (swap! errors into (:errors res))
                        (let [def-name (:value res)]
                          (swap! urn->def assoc ref-val def-name)
                          (swap! (if in-allof-item? allof-targets direct-targets) conj def-name))))

                    (string/starts-with? ref-val "urn:")
                    (err! :schema/unknown-urn
                          (str "Unrecognized external URN $ref: " ref-val)
                          (conj path "$ref"))

                    :else
                    (err! :schema/remote-ref
                          (str "Consumer schema $ref must be a local # fragment or urn:citena:schema: URN: "
                               ref-val)
                          (conj path "$ref")))))
              (doseq [[k v] x]
                (cond
                  (contains? non-schema-value-keys k)
                  nil

                  (and (contains? schema-map-dict-keys k) (map? v))
                  (doseq [[prop-k subschema] v]
                    (scan subschema (conj path k prop-k) false))

                  (and (= "allOf" k) (sequential? v))
                  (doseq [[idx item] (map-indexed vector v)]
                    (scan item (conj path "allOf" idx) true))

                  :else
                  (scan v (conj path k) false))))

            (sequential? x)
            (doseq [[idx item] (map-indexed vector x)]
              (scan item (conj path idx) false))))]
    (scan node [] false)
    {:errors @errors
     :direct-targets @direct-targets
     :allof-targets @allof-targets
     :urn->def @urn->def}))

(defn- bfs-closure
  "Deterministically computes the reachable node set from `seeds` via sorted
  BFS where `(neighbors-fn node)` yields candidate neighbor nodes."
  [seeds neighbors-fn]
  (loop [pending (vec (sort seeds))
         seen #{}]
    (if-let [item (first pending)]
      (if (contains? seen item)
        (recur (subvec pending 1) seen)
        (let [next-items (sort (remove seen (neighbors-fn item)))]
          (recur (into (subvec pending 1) next-items)
                 (conj seen item))))
      seen)))

(defn- transitive-citena-defs
  [roots all-defs defs-path]
  (let [reachable (bfs-closure roots
                               #(filter (partial contains? all-defs)
                                        (collect-local-def-refs (get all-defs %) defs-path)))]
    (into {} (map (fn [d] [d (get all-defs d)])) reachable)))

(defn- union-branch-refs
  "Returns local `#/$defs/<name>` targets appearing directly inside `oneOf` or
  `anyOf` branches of `schema-node` (including nested inline unions)."
  [schema-node defs-path]
  (if-not (map? schema-node)
    #{}
    (let [direct-ref (when-let [r (get schema-node "$ref")]
                       (when (and (string? r) (string/starts-with? r defs-path))
                         #{(subs r (count defs-path))}))]
      (reduce (fn [acc k]
                (if-let [branches (get schema-node k)]
                  (if (sequential? branches)
                    (reduce (fn [a b] (into a (union-branch-refs b defs-path))) acc branches)
                    acc)
                  acc))
              (or direct-ref #{})
              ["oneOf" "anyOf"]))))

(defn- non-branch-refs
  "Returns local `#/$defs/<name>` targets referenced from non-union-branch
  positions (such as `properties` or `items`) inside `schema-node`."
  [schema-node defs-path]
  (if-not (map? schema-node)
    #{}
    (reduce-kv (fn [acc k v]
                 (if (or (= "oneOf" k) (= "anyOf" k))
                   (if (sequential? v)
                     (reduce (fn [a b]
                               (if (and (map? b) (contains? b "$ref"))
                                 a
                                 (into a (non-branch-refs b defs-path))))
                             acc
                             v)
                     acc)
                   (into acc (collect-local-def-refs v defs-path))))
               #{}
               (dissoc schema-node "$ref"))))

(defn- collect-closed-needed-defs
  [direct-targets allof-targets base-defs defs-path]
  (let [in-base? #(contains? base-defs %)
        allof-open-set (bfs-closure allof-targets
                                    #(filter in-base? (union-branch-refs (get base-defs %) defs-path)))
        closed-seeds (reduce (fn [acc d]
                               (into acc (filter in-base? (non-branch-refs (get base-defs d) defs-path))))
                             (set direct-targets)
                             allof-open-set)]
    (bfs-closure closed-seeds
                 #(filter in-base? (collect-local-def-refs (get base-defs %) defs-path)))))

(declare open-allof-node)

(defn- open-def-entry
  [state def-name base-defs closed-needed defs-path visiting]
  (if-let [existing (get-in state [:opened-name def-name])]
    [state existing]
    (let [raw-def (get base-defs def-name)
          [state' opened-def]
          (open-allof-node state raw-def base-defs closed-needed defs-path (conj visiting def-name))]
      (if (= raw-def opened-def)
        [(assoc-in state' [:opened-name def-name] def-name) def-name]
        (let [final-name (if (contains? closed-needed def-name)
                           (str def-name ".open")
                           def-name)]
          [(-> state'
               (assoc-in [:defs final-name] opened-def)
               (assoc-in [:opened-name def-name] final-name))
           final-name])))))

(defn- open-allof-node
  "Recursively strips `additionalProperties: false` from an `allOf`-targeted
  object schema and opens direct `oneOf`/`anyOf` `#/$defs/` object branches,
  splitting into `<Def>.open` whenever a targeted definition is also required
  by a closed reference."
  [state schema-node base-defs closed-needed defs-path visiting]
  (if-not (map? schema-node)
    [state schema-node]
    (let [[state1 opened-node]
          (reduce (fn [[st node] union-k]
                    (if (sequential? (get node union-k))
                      (let [[st' new-branches]
                            (reduce
                             (fn [[s acc] branch]
                               (let [r (when (map? branch) (get branch "$ref"))]
                                 (if (and (string? r) (string/starts-with? r defs-path))
                                   (let [bname (subs r (count defs-path))]
                                     (if (and (contains? base-defs bname)
                                              (not (contains? visiting bname)))
                                       (let [[s2 final-bname]
                                             (open-def-entry s bname base-defs closed-needed defs-path visiting)]
                                         [s2 (conj acc (assoc branch "$ref" (str defs-path final-bname)))])
                                       [s (conj acc branch)]))
                                   (let [[s2 opened-branch]
                                         (open-allof-node s branch base-defs closed-needed defs-path visiting)]
                                     [s2 (conj acc opened-branch)]))))
                             [st []]
                             (get node union-k))]
                        [st' (assoc node union-k new-branches)])
                      [st node]))
                  [state schema-node]
                  ["oneOf" "anyOf"])
          stripped (if (= false (get opened-node "additionalProperties"))
                     (dissoc opened-node "additionalProperties")
                     opened-node)]
      [state1 stripped])))

(defn- prepare-bundled-defs
  [direct-targets allof-targets all-defs defs-path closure-mode]
  (let [all-roots (into direct-targets allof-targets)
        base-defs (transitive-citena-defs all-roots all-defs defs-path)]
    (if (not= :unevaluated-properties closure-mode)
      {:defs base-defs
       :allof-def-name (into {} (map (fn [d] [d d])) allof-targets)}
      (let [closed-needed (collect-closed-needed-defs direct-targets allof-targets base-defs defs-path)
            final-state
            (reduce (fn [st target-name]
                      (let [[st' final-name]
                            (open-def-entry st target-name base-defs closed-needed defs-path #{})]
                        (assoc-in st' [:allof-def-name target-name] final-name)))
                    {:defs base-defs
                     :opened-name {}
                     :allof-def-name {}}
                    (sort allof-targets))]
        {:defs (:defs final-state)
         :allof-def-name (:allof-def-name final-state)}))))

(defn- rewrite-bundled-schema
  [node urn->def allof-def-name defs-path open-allof?]
  (let [rewrite
        (fn rewrite [x in-allof-item?]
          (cond
            (map? x)
            (let [has-citena-allof?
                  (and open-allof?
                       (sequential? (get x "allOf"))
                       (boolean (some (fn [item]
                                        (and (map? item)
                                             (contains? urn->def (get item "$ref"))))
                                      (get x "allOf"))))
                  rebuilt
                  (reduce-kv (fn [acc k v]
                               (cond
                                 (contains? non-schema-value-keys k)
                                 (assoc acc k v)

                                 (and (contains? schema-map-dict-keys k) (map? v))
                                 (assoc acc k (update-vals v #(rewrite % false)))

                                 (and (= "$ref" k) (string? v) (contains? urn->def v))
                                 (let [base-def (get urn->def v)
                                       final-def (if in-allof-item?
                                                   (get allof-def-name base-def base-def)
                                                   base-def)]
                                   (assoc acc k (str defs-path final-def)))

                                 (and (= "allOf" k) (sequential? v))
                                 (assoc acc k (mapv #(rewrite % true) v))

                                 :else
                                 (assoc acc k (rewrite v false))))
                             {}
                             x)]
              (if (and has-citena-allof?
                       (not (contains? rebuilt "unevaluatedProperties"))
                       (not (contains? rebuilt "additionalProperties")))
                (assoc rebuilt "unevaluatedProperties" false)
                rebuilt))

            (vector? x) (mapv #(rewrite % false) x)
            (sequential? x) (mapv #(rewrite % false) x)
            :else x))]
    (rewrite node false)))

(defn bundle-schema
  "Resolves offline `urn:citena:schema:<name>#/$defs/<Def>` (and manifest root
  `urn:citena:schema:<name>`) references inside a consumer Draft 2020-12 JSON
  Schema map into a single deterministic, self-contained Draft 2020-12 JSON
  Schema with sorted keys and local `#/$defs/citena.*` pointers.

  Options:
  - `:registry` — Malli schema registry (defaults to `base-registry`).
  - `:closure-mode` — `:additional-properties` (default, keeps all bundled
    `citena.*` objects strictly closed) or `:unevaluated-properties` (allows
    `allOf` extension of `citena.*` object and union targets with
    `unevaluatedProperties: false` on extending objects).

  Returns a `citena.result` holding `{:schema map :json pretty-json-string}`."
  ([consumer-schema]
   (bundle-schema consumer-schema {}))
  ([consumer-schema {:keys [registry closure-mode]
                     :or {registry core-definitions
                          closure-mode :additional-properties}}]
   (cond
     (not (map? consumer-schema))
     (result/err :schema/invalid-input
                 "Consumer schema must be a JSON object map"
                 [])

     (not (contains? #{:additional-properties :unevaluated-properties} closure-mode))
     (result/err :schema/invalid-closure-mode
                 (str "Unsupported closure-mode (expected :additional-properties or :unevaluated-properties): "
                      (pr-str closure-mode))
                 [:closure-mode])

     :else
     (let [schema-cfg (defaults/section :schema)
           draft (:draft schema-cfg)
           defs-path (:definitions_path schema-cfg)
           normalized (stringify-json-keys consumer-schema)
           declared-draft (get normalized "$schema")]
       (if (and (some? declared-draft) (not= draft declared-draft))
         (result/err :schema/unsupported-draft
                     (str "Unsupported $schema dialect (expected " draft "): " (pr-str declared-draft))
                     ["$schema"])
         (let [all-defs (collect-all-defs registry defs-path)
               export-index (build-export-def-index registry draft defs-path all-defs)
               {:keys [errors direct-targets allof-targets urn->def]}
               (scan-consumer-schema normalized export-index)]
           (if (seq errors)
             (result/errors errors)
             (let [open-allof? (= :unevaluated-properties closure-mode)
                   {:keys [defs allof-def-name]}
                   (prepare-bundled-defs direct-targets allof-targets all-defs defs-path closure-mode)
                   existing-defs (or (get normalized "$defs") {})
                   collision-errs
                   (into []
                         (keep (fn [def-name]
                                 (when (contains? existing-defs def-name)
                                   (result/error :schema/def-collision
                                                 (str "Consumer $defs already defines colliding definition: " def-name)
                                                 ["$defs" def-name]))))
                         (sort (keys defs)))]
               (if (seq collision-errs)
                 (result/errors collision-errs)
                 (let [rewritten (rewrite-bundled-schema normalized urn->def allof-def-name defs-path open-allof?)
                       rewritten-defs (or (get rewritten "$defs") {})
                       merged-defs (merge rewritten-defs defs)
                       with-defs (cond-> (assoc rewritten "$schema" draft)
                                   (seq merged-defs) (assoc "$defs" merged-defs))
                       sorted (sort-keys-deep with-defs)
                       rendered (str (json/generate-string sorted {:pretty true}) "\n")]
                   (assert-no-remote-id! sorted [])
                   (result/ok {:schema sorted
                               :json rendered})))))))))))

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
