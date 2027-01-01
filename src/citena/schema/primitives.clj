(ns citena.schema.primitives
  "Shared primitive Malli schemas, canonical enum values, regexes, and
  parameterized configuration schema builders shared between `citena.defaults`
  and `citena.schema.definitions`.")

(def rfc6901-pointer-re
  "Regular expression matching an empty string or valid RFC 6901 JSON Pointer."
  #"^(?:|/(?:[^~]|~[01])*)$")

(def rfc6901-pointer-schema
  "Malli regex schema enforcing an empty string or valid RFC 6901 JSON Pointer."
  [:re {:error/message "must be an empty string or RFC 6901 JSON Pointer starting with /"}
   rfc6901-pointer-re])

(def non-empty-string
  [:string {:min 1}])

(def non-negative-int
  [:int {:min 0}])

(def positive-int
  [:int {:min 1}])

(def sha256-digest
  [:re {:error/message "must be sha256:<64 lowercase hex chars>"}
   #"^sha256:[0-9a-f]{64}$"])

(def snapshot-path-re
  "Regex enforcing safe relative paths inside `citena/snapshots/` (no leading slash,
  Windows drive prefix, backslash, CR/LF, empty segments, `.`, or `..`)."
  #"^(?![A-Za-z]:)(?:[^/\\.\r\n][^/\\\r\n]*|\.[^/\\.\r\n][^/\\\r\n]*|\.\.[^/\\\r\n]+)(?:/(?:[^/\\.\r\n][^/\\\r\n]*|\.[^/\\.\r\n][^/\\\r\n]*|\.\.[^/\\\r\n]+))*$")

(def snapshot-path-schema
  [:re {:error/message "must be a safe relative path without leading slash, drive prefix, or '..' segments"}
   snapshot-path-re])

(def vcs-rev
  [:re {:error/message "must be a non-empty printable VCS revision token without whitespace or control characters"}
   #"^[!-~]+$"])

(def iso8601-string
  [:re {:error/message "must be an ISO-8601 date or timestamp string"}
   #"^\d{4}-\d{2}-\d{2}(?:T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2}))?$"])

(def normalizer-id-re
  "Regular expression matching symbolic normalizer identifiers (`builtin:<name>`
  or `cmd:<name>`)."
  #"^(?:builtin|cmd):[a-z0-9][a-z0-9._-]*$")

(def normalizer-id-schema
  [:re {:error/message "must be a symbolic normalizer ID of the form builtin:<name> or cmd:<name>"}
   normalizer-id-re])

(def media-type-re
  "Regular expression matching RFC 9110 media type tokens (`type/subtype`)."
  #"^[a-z0-9][a-z0-9!#$&^_.+-]*/[a-z0-9][a-z0-9!#$&^_.+-]*$")

(def media-type-schema
  [:re {:error/message "must be a canonical media type (type/subtype)"}
   media-type-re])

(def normalizer-envelope-kind-values
  [:document :heading_section :paragraph :list_item :blockquote :fenced_code :table
   :css :json_pointer :columns :border_section])

(def visibility-values
  [:public :private :copyrighted])

(def witness-kind-values
  [:vcs_file :discussion :change_request :ci_run :web_doc
   :local_file :local_cli :experiment :bibliographic :external])

(def provider-format-values
  [:markdown :json :html :cli])

(def origin-values
  [:cited :original :uncited])

(def edge-relation-values
  [:derives_from :supports :refines :contradicts :supersedes :axiomatizes])

(def provider-projection-kind-values
  [:raw :json_pointer :css :heading_section :output_scope :thread_snapshot])

(def attestation-tier-values
  [:ci_signed :ci_logged :local_reproducible :local_claimed])

(def outer-churn-policy-values
  [:report :suppress])

(def match-mode-values
  [:raw_markdown :rendered_text])

(def check-mode-values
  [:layered :full])

(def drift-status-values
  [:fresh :ambient_update :context_drift :quote_drift :unanchored])

(def ancestry-status-values
  [:fast_forward :non_fast_forward :unrelated :unknown])

(def watch-kind-values
  [:file_glob :vcs_refs :thread :json_collection])

(def store-kind-values
  [:mirror :local_checkout :fork :remote :swhid :archive])

(def route-layer-values
  [:shipped :user :project])

(def route-scheme-values
  [:https :http])

(defn keyword-enum
  "Builds a strict Malli `:enum` schema from keyword values."
  [kws]
  (into [:enum] kws))

(defn string-or-keyword-enum
  "Builds a permissive Malli `:enum` schema accepting both string and keyword
  representations of `kws` (for un-decoded `citena.defaults` overrides)."
  [kws]
  (into [:enum] (concat (map name kws) kws)))

(def visibility-schema
  (keyword-enum visibility-values))

(def witness-kind-enum
  (keyword-enum witness-kind-values))

(def ignore-span-schema
  [:map {:closed true}
   [:start non-empty-string]
   [:end non-empty-string]
   [:max_chars {:optional true} positive-int]])

(defn build-source-profile-schema
  "Builds the closed Malli schema for a volatility profile entry."
  [{:keys [outer-churn ignore-span normalizer-id]
    :or {normalizer-id normalizer-id-schema}}]
  [:map {:closed true}
   [:extends {:optional true} non-empty-string]
   [:outer_churn {:optional true} outer-churn]
   [:html_exclude {:optional true} [:vector non-empty-string]]
   [:html_exclude_extra {:optional true} [:vector non-empty-string]]
   [:ignore_spans {:optional true} [:vector {:min 1} ignore-span]]
   [:normalizer {:optional true} normalizer-id]])

(defn build-provider-projection-schema
  "Builds the closed Malli schema for a provider projection entry, enforcing
  `rfc6901-pointer-schema` on `:pointer` across both `citena.defaults` and
  `citena.schema`."
  [{:keys [kind provider-format]}]
  [:map {:closed true}
   [:kind kind]
   [:pointer {:optional true} rfc6901-pointer-schema]
   [:value {:optional true} non-empty-string]
   [:exclude {:optional true} [:vector non-empty-string]]
   [:inner_format {:optional true} provider-format]])

(defn build-bare-archive-dir-store-schema
  "Builds the closed Malli schema for a read-only bare-archive directory root
  store entry (matching `git-worktree-manager`'s bare-archive backup layout)."
  [{:keys [bare-archive-kind]}]
  [:map {:closed true}
   [:kind bare-archive-kind]
   [:path non-empty-string]
   [:read_only {:optional true} [:= true]]
   [:layout {:optional true} non-empty-string]
   [:notes {:optional true} :string]])

(defn build-structured-store-schema
  "Builds the closed Malli schema for a structured non-bare-archive store
  entry (individual mirror, local checkout, fork, remote, SWHID, or archive)."
  [{:keys [store-kind]}]
  [:map {:closed true}
   [:kind {:optional true} store-kind]
   [:path {:optional true} non-empty-string]
   [:url {:optional true} non-empty-string]
   [:locator {:optional true} non-empty-string]
   [:writable {:optional true} :boolean]
   [:read_only {:optional true} :boolean]
   [:notes {:optional true} :string]])

(defn build-store-entry-schema
  "Builds the Malli schema for a single `stores.<ns>` entry: a non-empty string
  (path, URL, mirror URI, or SWHID locator), a read-only `:bare_archive_dir`
  directory root, or a structured store map."
  [{:keys [bare-archive-dir structured-store]}]
  [:or
   non-empty-string
   bare-archive-dir
   structured-store])

(def store-entry-schema
  "Default Malli schema for a single store/locator entry accepting string or
  keyword enum tags."
  (build-store-entry-schema
   {:bare-archive-dir (build-bare-archive-dir-store-schema
                       {:bare-archive-kind (string-or-keyword-enum [:bare_archive_dir])})
    :structured-store (build-structured-store-schema
                       {:store-kind (string-or-keyword-enum store-kind-values)})}))

(defn build-provider-descriptor-schema
  "Builds the closed Malli schema for a provider descriptor or override."
  [{:keys [witness-kind provider-format projection required-base?]
    :or {required-base? false}}]
  [:map {:closed true}
   (if required-base?
     [:witness_kind witness-kind]
     [:witness_kind {:optional true} witness-kind])
   (if required-base?
     [:format provider-format]
     [:format {:optional true} provider-format])
   [:projection {:optional true} projection]
   [:presentation_url_template {:optional true} non-empty-string]
   [:fetch_url_template {:optional true} non-empty-string]
   [:snapshot_backed {:optional true} :boolean]
   [:code_ref_target {:optional true} :boolean]
   [:conditional_http {:optional true} :boolean]
   [:attestation_fields {:optional true} [:vector non-empty-string]]
   [:description {:optional true} :string]])

(defn build-route-rule-schema
  "Builds the closed Malli schema for a route rule entry."
  [{:keys [map-key scheme witness-kind layer]}]
  [:map {:closed true}
   [:schemes {:optional true} [:vector {:min 1} scheme]]
   [:host non-empty-string]
   [:path non-empty-string]
   [:query {:optional true} [:map-of map-key non-empty-string]]
   [:fragment {:optional true} non-empty-string]
   [:provider non-empty-string]
   [:witness_kind {:optional true} witness-kind]
   [:target {:optional true} [:map-of map-key :string]]
   [:private {:optional true} :boolean]
   [:layer {:optional true} layer]
   [:description {:optional true} :string]])

(defn build-policy-config-schema
  "Builds the closed Malli schema for `:policy` configuration."
  [{:keys [attestation-tier]}]
  [:map {:closed true}
   [:require_public {:optional true} :boolean]
   [:min_attestation {:optional true} [:maybe attestation-tier]]
   [:forbid_unused_witnesses {:optional true} :boolean]])

(defn build-config-schema
  "Builds the closed Malli schema form for `citena.yaml`
  (`resources/citena/defaults.yaml`).

  Parameterized over sub-schema forms so `citena.defaults` (which accepts both
  string and keyword enum values with keywordized `:map-of` keys) and
  `citena.schema` (`:citena/Config`, which uses canonical `[:ref :citena/...]`
  definitions for Draft 2020-12 JSON Schema export) share a single source of
  truth."
  [{:keys [map-key match-mode check-mode drift-status profile policy-config
           provider-override route-rule store-entry normalizer-id]
    :or {store-entry store-entry-schema
         normalizer-id normalizer-id-schema}}]
  [:map {:closed true}
   [:anchor {:optional true}
    [:map {:closed true}
     [:allow_duplicate_keys {:optional true} :boolean]
     [:hash_algorithm {:optional true} [:= "sha256"]]
     [:match_mode {:optional true} match-mode]
     [:max_aliases {:optional true} non-negative-int]]]
   [:capture {:optional true}
    [:map {:closed true}
     [:max_stdout_bytes {:optional true} positive-int]
     [:timeout_seconds {:optional true} positive-int]]]
   [:drift {:optional true}
    [:map {:closed true}
     [:check_mode {:optional true} check-mode]
     [:fail_on {:optional true} [:vector drift-status]]
     [:profiles {:optional true} [:map-of map-key profile]]
     [:show_suppressed {:optional true} :boolean]
     [:strict {:optional true} :boolean]
     [:watch_gaps {:optional true} :boolean]]]
   [:emit {:optional true}
    [:map {:closed true}
     [:citations_filename {:optional true} non-empty-string]
     [:drift_report_filename {:optional true} non-empty-string]
     [:primary_filename {:optional true} non-empty-string]
     [:provenance_filename {:optional true} non-empty-string]
     [:rationale_filename {:optional true} non-empty-string]
     [:schemas_dir {:optional true} non-empty-string]]]
   [:limits {:optional true}
    [:map {:closed true}
     [:max_ast_nodes {:optional true} positive-int]
     [:max_file_bytes {:optional true} positive-int]
     [:max_ignore_span_chars {:optional true} positive-int]
     [:max_recovery_candidates {:optional true} positive-int]
     [:max_yaml_code_points {:optional true} positive-int]]]
   [:normalizer {:optional true}
    [:map {:closed true}
     [:default_by_media_type {:optional true} [:map-of map-key normalizer-id]]
     [:max_stdout_bytes {:optional true} positive-int]
     [:timeout_seconds {:optional true} positive-int]]]
   [:policy {:optional true} policy-config]
   [:privacy {:optional true}
    [:map {:closed true}
     [:redacted_excerpt_placeholder {:optional true} non-empty-string]
     [:redacted_path_placeholder {:optional true} non-empty-string]
     [:show_private {:optional true} :boolean]]]
   [:project {:optional true}
    [:map {:closed true}
     [:default_dir {:optional true} non-empty-string]
     [:snapshots_dir {:optional true} non-empty-string]]]
   [:providers {:optional true} [:map-of map-key provider-override]]
   [:routes {:optional true} [:map-of map-key route-rule]]
   [:schema {:optional true}
    [:map {:closed true}
     [:definitions_path {:optional true} non-empty-string]
     [:draft {:optional true} non-empty-string]
     [:exported_schemas {:optional true} [:vector non-empty-string]]]]
   [:stores {:optional true} [:map-of map-key [:vector store-entry]]]])
