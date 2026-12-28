(ns citena.defaults
  "Loads shipped defaults from `resources/citena/defaults.yaml` and merges
  sparse caller or project overrides."
  (:require
   [citena.result :as result]
   [citena.yaml :as yaml]
   [clojure.java.io :as io]
   [malli.core :as m]
   [malli.error :as me]
   [malli.transform :as mt]
   [medley.core :as medley]))

(def ^:private defaults-resource "citena/defaults.yaml")
(def ^:private providers-resource "citena/providers.yaml")
(def ^:private routes-resource "citena/routes.yaml")

(def ^:private non-empty-string
  [:string {:min 1}])

(def ^:private pos-int-schema
  [:int {:min 1}])

(def ^:private ignore-span-schema
  [:map {:closed true}
   [:start non-empty-string]
   [:end non-empty-string]
   [:max_chars {:optional true} pos-int-schema]])

(def ^:private profile-schema
  [:map {:closed true}
   [:extends {:optional true} non-empty-string]
   [:outer_churn {:optional true} [:enum "report" "suppress" :report :suppress]]
   [:html_exclude {:optional true} [:vector non-empty-string]]
   [:html_exclude_extra {:optional true} [:vector non-empty-string]]
   [:ignore_spans {:optional true} [:vector {:min 1} ignore-span-schema]]])

(def ^:private provider-format-enum
  [:enum "markdown" "json" "html" "cli" :markdown :json :html :cli])

(def ^:private provider-witness-kind-enum
  [:enum "git_file" "github_issue" "github_pr" "github_pr_comment"
   "ci_run" "web_doc" "local_file" "local_cli" "experiment" "bibliographic"
   :git_file :github_issue :github_pr :github_pr_comment
   :ci_run :web_doc :local_file :local_cli :experiment :bibliographic])

(def ^:private provider-projection-schema
  [:map {:closed true}
   [:kind [:enum "raw" "json_pointer" "html_element" "heading_section" "output_scope"
           :raw :json_pointer :html_element :heading_section :output_scope]]
   [:pointer {:optional true} :string]
   [:selector {:optional true} non-empty-string]
   [:exclude {:optional true} [:vector non-empty-string]]
   [:inner_format {:optional true} provider-format-enum]])

(def ^:private provider-descriptor-schema
  [:map {:closed true}
   [:witness_kind {:optional true} provider-witness-kind-enum]
   [:format {:optional true} provider-format-enum]
   [:projection {:optional true} provider-projection-schema]
   [:presentation_url_template {:optional true} non-empty-string]
   [:attestation_fields {:optional true} [:vector non-empty-string]]
   [:description {:optional true} :string]])

(def ^:private route-rule-schema
  [:map {:closed true}
   [:schemes {:optional true} [:vector {:min 1} [:enum "https" "http" :https :http]]]
   [:host non-empty-string]
   [:path non-empty-string]
   [:query {:optional true} [:map-of :keyword non-empty-string]]
   [:provider non-empty-string]
   [:witness_kind {:optional true} provider-witness-kind-enum]
   [:target {:optional true} [:map-of :keyword :string]]
   [:private {:optional true} :boolean]
   [:layer {:optional true} [:enum "shipped" "user" "project" :shipped :user :project]]
   [:description {:optional true} :string]])

(def ^:private policy-config-schema
  [:map {:closed true}
   [:require_public {:optional true} :boolean]
   [:min_attestation {:optional true}
    [:maybe [:enum "ci_signed" "ci_logged" "local_reproducible" "local_claimed"
             :ci_signed :ci_logged :local_reproducible :local_claimed]]]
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
           provider-override route-rule]}]
  [:map {:closed true}
   [:anchor {:optional true}
    [:map {:closed true}
     [:allow_duplicate_keys {:optional true} :boolean]
     [:hash_algorithm {:optional true} [:= "sha256"]]
     [:match_mode {:optional true} match-mode]
     [:max_aliases {:optional true} [:int {:min 0}]]]]
   [:capture {:optional true}
    [:map {:closed true}
     [:max_stdout_bytes {:optional true} pos-int-schema]
     [:timeout_seconds {:optional true} pos-int-schema]]]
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
     [:drift_report_filename {:optional true} non-empty-string]
     [:primary_filename {:optional true} non-empty-string]
     [:provenance_filename {:optional true} non-empty-string]
     [:rationale_filename {:optional true} non-empty-string]
     [:schemas_dir {:optional true} non-empty-string]]]
   [:limits {:optional true}
    [:map {:closed true}
     [:max_ast_nodes {:optional true} pos-int-schema]
     [:max_file_bytes {:optional true} pos-int-schema]
     [:max_ignore_span_chars {:optional true} pos-int-schema]
     [:max_recovery_candidates {:optional true} pos-int-schema]
     [:max_yaml_code_points {:optional true} pos-int-schema]]]
   [:parser_worker {:optional true}
    [:map {:closed true}
     [:max_frame_bytes {:optional true} pos-int-schema]
     [:timeout_seconds {:optional true} pos-int-schema]]]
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
   [:synthesis {:optional true}
    [:map {:closed true}
     [:lock_path {:optional true} non-empty-string]
     [:max_stdout_bytes {:optional true} pos-int-schema]
     [:timeout_seconds {:optional true} pos-int-schema]]]])

(def ^:private config-schema
  "Compiled closed Malli schema mirroring `resources/citena/defaults.yaml`."
  (m/schema
   (build-config-schema
    {:map-key :keyword
     :match-mode [:enum "raw_markdown" "rendered_text" :raw_markdown :rendered_text]
     :check-mode [:enum "layered" "full" :layered :full]
     :drift-status [:enum "fresh" "ambient_update" "context_drift" "quote_drift" "unanchored"
                    :fresh :ambient_update :context_drift :quote_drift :unanchored]
     :profile profile-schema
     :policy-config policy-config-schema
     :provider-override provider-descriptor-schema
     :route-rule route-rule-schema})))

(defn- normalize-key
  [k]
  (if (and (string? k) (pos? (count k)))
    (keyword k)
    k))

(def ^:private key-transformer
  "Normalizes valid non-empty string keys to keywords across `:map` and
  `:map-of` nodes without mutating enum string or keyword values."
  (mt/transformer
   (mt/key-transformer {:decode normalize-key})
   {:decoders {:map-of {:enter (fn [x] (if (map? x) (update-keys x normalize-key) x))}}}))

(def ^:private untrusted-parser-worker-top-keys
  #{:parser_workers :parsers})

(def ^:private untrusted-parser-worker-subkeys
  #{:cmd :command :commands :argv :workers :bin :exec :executable :markdown :html :json :cli})

(def ^:private untrusted-capture-top-keys
  #{:capture_cmds :capture_commands :capture_plugins :captures})

(def ^:private untrusted-capture-subkeys
  #{:cmd :command :commands :cmds :argv :plugins :bin :exec :executable :env_allowlist :allow_env :env})

(defn- untrusted-command-error
  [normalized]
  (let [pw-top-bad (first (filter #(contains? normalized %) untrusted-parser-worker-top-keys))
        pw (get normalized :parser_worker)
        pw-sub-bad (when (map? pw)
                     (first (filter #(contains? pw %) untrusted-parser-worker-subkeys)))
        cap-top-bad (first (filter #(contains? normalized %) untrusted-capture-top-keys))
        cap (get normalized :capture)
        cap-sub-bad (when (map? cap)
                      (first (filter #(contains? cap %) untrusted-capture-subkeys)))]
    (cond
      (some? pw-top-bad)
      (result/err :parser/untrusted-command
                  (str "Project manifests must not declare external parser worker commands (" (name pw-top-bad)
                       "); configure parser workers via CLI --parser-worker or $XDG_CONFIG_HOME/citena/config.yaml")
                  [pw-top-bad])

      (some? pw-sub-bad)
      (result/err :parser/untrusted-command
                  (str "Project manifests must not declare external parser worker commands (parser_worker."
                       (name pw-sub-bad)
                       "); configure parser workers via CLI --parser-worker or $XDG_CONFIG_HOME/citena/config.yaml")
                  [:parser_worker pw-sub-bad])

      (some? cap-top-bad)
      (result/err :capture/untrusted-command
                  (str "Project manifests must not declare capture plugin commands (" (name cap-top-bad)
                       "); configure capture commands via CLI --capture-cmd or $XDG_CONFIG_HOME/citena/config.yaml")
                  [cap-top-bad])

      (some? cap-sub-bad)
      (result/err :capture/untrusted-command
                  (str "Project manifests must not declare capture plugin commands (capture."
                       (name cap-sub-bad)
                       "); configure capture commands via CLI --capture-cmd or $XDG_CONFIG_HOME/citena/config.yaml")
                  [:capture cap-sub-bad])

      :else nil)))

(defn validate-override
  "Validates and normalizes a sparse configuration override map against the
  closed `resources/citena/defaults.yaml` schema, rejecting unknown sections,
  unknown fields, executable parser worker or capture command declarations, and
  malformed values."
  [overrides]
  (cond
    (nil? overrides)
    (result/ok nil)

    (not (map? overrides))
    (result/err :defaults/invalid-override
                "Configuration overrides must be a map")

    :else
    (let [normalized (m/decode config-schema overrides key-transformer)]
      (if-let [untrusted (untrusted-command-error normalized)]
        untrusted
        (if-let [explanation (m/explain config-schema normalized)]
          (let [with-msgs (me/with-error-messages explanation)]
            (result/errors
             (mapv (fn [{:keys [in type message]}]
                     (let [path (vec in)
                           unknown? (= ::m/extra-key type)]
                       (result/error (if unknown? :defaults/unknown-key :defaults/invalid-value)
                                     (if unknown?
                                       (str "Unknown configuration key " (pr-str path))
                                       (str "Invalid configuration value"
                                            (when (seq path) (str " at " (pr-str path)))
                                            ": " message))
                                     path)))
                   (:errors with-msgs))))
          (result/ok normalized))))))

(defn deep-merge
  "Recursively merges maps while replacing non-map values (including vectors)
  whole."
  [base override]
  (if (and (map? base) (map? override))
    (medley/deep-merge base override)
    override))

(defn load-defaults
  "Reads and parses `resources/citena/defaults.yaml` into a `citena.result`."
  []
  (if-let [url (io/resource defaults-resource)]
    (yaml/parse-string (slurp url :encoding "UTF-8") {:key-fn keyword})
    (result/err :defaults/missing-resource
                (str "Missing shipped defaults resource: " defaults-resource))))

(def ^:private cached-defaults
  (delay (load-defaults)))

(defn shipped-defaults
  "Returns the parsed shipped defaults result envelope (cached per process)."
  []
  @cached-defaults)

(defn resolve-config
  "Validates and merges sparse map `overrides` onto `base` (or shipped defaults
  when called with one argument), returning a `citena.result`."
  ([overrides]
   (result/bind (shipped-defaults) #(resolve-config % overrides)))
  ([base overrides]
   (result/bind (validate-override overrides)
                (fn [normalized]
                  (if (nil? normalized)
                    (result/ok base)
                    (result/ok (deep-merge base normalized)))))))

(defn load-shipped-providers
  "Reads and parses `resources/citena/providers.yaml` into a `citena.result`
  containing the string-keyed provider descriptor map."
  []
  (if-let [url (io/resource providers-resource)]
    (result/map-ok
     (yaml/parse-string (slurp url :encoding "UTF-8") {:key-fn identity})
     (fn [doc]
       (if (map? (get doc "providers"))
         (get doc "providers")
         {})))
    (result/err :defaults/missing-resource
                (str "Missing shipped providers resource: " providers-resource))))

(def ^:private cached-shipped-providers
  (delay (load-shipped-providers)))

(defn shipped-providers
  "Returns the parsed shipped providers result envelope (cached per process)."
  []
  @cached-shipped-providers)

(defn- normalize-string-keyed-map
  [m]
  (if (map? m)
    (reduce-kv (fn [acc k v]
                 (assoc acc (if (keyword? k) (name k) (str k)) v))
               {}
               m)
    {}))

(defn merge-layered-providers
  "Merges declarative provider descriptors across shipped, user, and project
  layers by provider ID using `deep-merge`."
  [shipped user-providers project-providers]
  (-> (normalize-string-keyed-map shipped)
      (deep-merge (normalize-string-keyed-map user-providers))
      (deep-merge (normalize-string-keyed-map project-providers))))

(defn load-shipped-routes
  "Reads and parses `resources/citena/routes.yaml` into a `citena.result`
  containing the string-keyed route rule map."
  []
  (if-let [url (io/resource routes-resource)]
    (result/map-ok
     (yaml/parse-string (slurp url :encoding "UTF-8") {:key-fn identity})
     (fn [doc]
       (if (map? (get doc "routes"))
         (get doc "routes")
         {})))
    (result/err :defaults/missing-resource
                (str "Missing shipped routes resource: " routes-resource))))

(def ^:private cached-shipped-routes
  (delay (load-shipped-routes)))

(defn shipped-routes
  "Returns the parsed shipped routes result envelope (cached per process)."
  []
  @cached-shipped-routes)

(defn- tag-route-layer
  [routes layer]
  (if (map? routes)
    (reduce-kv (fn [acc k v]
                 (let [rid (if (keyword? k) (name k) (str k))]
                   (assoc acc rid (if (map? v)
                                    (assoc v :layer layer)
                                    v))))
               {}
               routes)
    {}))

(defn merge-layered-routes
  "Merges alias-keyed route definitions across three ordered layers
  (`shipped` -> `user` -> `project`), tagging each route with its origin
  `:layer` before merging by string `route_id`."
  [shipped user-routes project-routes]
  (-> (tag-route-layer shipped :shipped)
      (merge (tag-route-layer user-routes :user))
      (merge (tag-route-layer project-routes :project))))

(defn section
  "Returns a top-level section map from shipped defaults, throwing if the
  bundled resource itself is invalid."
  [section-key]
  (let [res (shipped-defaults)]
    (if (result/ok? res)
      (get (:value res) section-key)
      (throw (ex-info "Invalid shipped defaults resource"
                      {:errors (:errors res)})))))
