(ns citena.defaults
  "Loads shipped defaults from `resources/citena/defaults.yaml` and merges
  sparse caller or project overrides."
  (:require
   [citena.result :as result]
   [citena.schema.primitives :as prim]
   [citena.yaml :as yaml]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [malli.core :as m]
   [malli.error :as me]
   [malli.transform :as mt]
   [medley.core :as medley]))

(def ^:private defaults-resource "citena/defaults.yaml")
(def ^:private providers-resource "citena/providers.yaml")
(def ^:private routes-resource "citena/routes.yaml")
(def ^:private version-resource "citena/VERSION")

(def ^:private cached-version
  (delay
    (if-let [url (io/resource version-resource)]
      (string/trim (slurp url :encoding "UTF-8"))
      "unknown")))

(defn citena-version
  "Returns the shipped `citena` version string from `resources/citena/VERSION`."
  []
  @cached-version)

(def ^:private profile-schema
  (prim/build-source-profile-schema
   {:outer-churn (prim/string-or-keyword-enum prim/outer-churn-policy-values)
    :ignore-span prim/ignore-span-schema}))

(def ^:private provider-format-enum
  (prim/string-or-keyword-enum prim/provider-format-values))

(def ^:private provider-witness-kind-enum
  (prim/string-or-keyword-enum prim/witness-kind-values))

(def ^:private provider-projection-schema
  (prim/build-provider-projection-schema
   {:kind (prim/string-or-keyword-enum prim/provider-projection-kind-values)
    :provider-format provider-format-enum}))

(def ^:private provider-descriptor-schema
  (prim/build-provider-descriptor-schema
   {:witness-kind provider-witness-kind-enum
    :provider-format provider-format-enum
    :projection provider-projection-schema
    :required-base? false}))

(def ^:private route-rule-schema
  (prim/build-route-rule-schema
   {:map-key :keyword
    :scheme (prim/string-or-keyword-enum prim/route-scheme-values)
    :witness-kind provider-witness-kind-enum
    :layer (prim/string-or-keyword-enum prim/route-layer-values)}))

(def ^:private policy-config-schema
  (prim/build-policy-config-schema
   {:attestation-tier (prim/string-or-keyword-enum prim/attestation-tier-values)}))

(def ^:private structured-store-schema
  [:and
   (prim/build-structured-store-schema
    {:store-kind (prim/string-or-keyword-enum prim/store-kind-values)})
   [:fn {:error/message "Structured store entry requires at least one of path, url, or locator"}
    (fn [m]
      (or (contains? m :path)
          (contains? m :url)
          (contains? m :locator)))]])

(def ^:private store-entry-schema
  (prim/build-store-entry-schema
   {:bare-archive-dir (prim/build-bare-archive-dir-store-schema
                       {:bare-archive-kind (prim/string-or-keyword-enum [:bare_archive_dir])})
    :structured-store structured-store-schema}))

(def build-config-schema
  "Builds the closed Malli schema form for `citena.yaml`
  (`resources/citena/defaults.yaml`)."
  prim/build-config-schema)

(def ^:private config-schema
  "Compiled closed Malli schema mirroring `resources/citena/defaults.yaml`."
  (m/schema
   (prim/build-config-schema
    {:map-key :keyword
     :match-mode (prim/string-or-keyword-enum prim/match-mode-values)
     :check-mode (prim/string-or-keyword-enum prim/check-mode-values)
     :drift-status (prim/string-or-keyword-enum prim/drift-status-values)
     :profile profile-schema
     :policy-config policy-config-schema
     :provider-override provider-descriptor-schema
     :route-rule route-rule-schema
     :store-entry store-entry-schema})))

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

(def ^:private untrusted-capture-top-keys
  #{:capture_cmds :capture_commands :capture_plugins :captures})

(def ^:private untrusted-capture-subkeys
  #{:cmd :command :commands :cmds :argv :plugins :bin :exec :executable :env_allowlist :allow_env :env})

(def ^:private untrusted-normalizer-top-keys
  #{:normalizer_cmds :normalizer_commands :normalizer_plugins :normalizers
    :normalizer_cmd :normalizer_argv})

(def ^:private untrusted-profile-normalizer-keys
  #{:normalizer_cmd :normalizer_cmds :normalizer_commands :normalizer_plugins
    :normalizer_argv :argv :cmd :command :commands :cmds})

(defn- untrusted-normalizer-value?
  [v]
  (cond
    (sequential? v) true
    (map? v) true
    (string? v) (boolean (or (string/includes? v "/")
                             (re-find #"\s" v)))
    :else false))

(defn- untrusted-command-error
  [normalized]
  (let [cap-top-bad (first (filter #(contains? normalized %) untrusted-capture-top-keys))
        cap (get normalized :capture)
        cap-sub-bad (when (map? cap)
                      (first (filter #(contains? cap %) untrusted-capture-subkeys)))
        norm-top-bad (first (filter #(contains? normalized %) untrusted-normalizer-top-keys))
        norm (get normalized :normalizer)
        norm-sub-bad (when (map? norm)
                       (first (filter #(contains? norm %) untrusted-capture-subkeys)))
        drift-profs (get-in normalized [:drift :profiles])
        prof-norm-bad (when (map? drift-profs)
                        (some (fn [[pid prof]]
                                (when (map? prof)
                                  (if-let [bad-k (first (filter #(contains? prof %) untrusted-profile-normalizer-keys))]
                                    [pid bad-k]
                                    (when (and (contains? prof :normalizer)
                                               (untrusted-normalizer-value? (:normalizer prof)))
                                      [pid :normalizer]))))
                              drift-profs))]
    (cond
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

      (some? norm-top-bad)
      (result/err :normalizer/untrusted-command
                  (str "Project manifests must not declare normalizer plugin commands (" (name norm-top-bad)
                       "); configure normalizer commands via CLI --normalizer-cmd, Nix wrappers, or $XDG_CONFIG_HOME/citena/config.yaml")
                  [norm-top-bad])

      (some? norm-sub-bad)
      (result/err :normalizer/untrusted-command
                  (str "Project manifests must not declare normalizer plugin commands (normalizer."
                       (name norm-sub-bad)
                       "); configure normalizer commands via CLI --normalizer-cmd, Nix wrappers, or $XDG_CONFIG_HOME/citena/config.yaml")
                  [:normalizer norm-sub-bad])

      (some? prof-norm-bad)
      (let [[pid bad-k] prof-norm-bad]
        (result/err :normalizer/untrusted-command
                    (str "Project profile " (name pid) " must not declare executable normalizer commands ("
                         (name bad-k)
                         "); configure normalizer commands via CLI --normalizer-cmd, Nix wrappers, or $XDG_CONFIG_HOME/citena/config.yaml")
                    [:drift :profiles pid bad-k]))

      :else nil)))

(defn validate-override
  "Validates and normalizes a sparse configuration override map against the
  closed `resources/citena/defaults.yaml` schema, rejecting unknown sections,
  unknown fields, executable capture command declarations, and malformed
  values."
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

(defn parse-cli-store-spec
  "Parses a CLI `--store <ns>=<spec>` string into `[ns-str spec-str]` wrapped
  in a `citena.result` envelope."
  [spec]
  (if-not (and (string? spec) (pos? (count spec)))
    (result/err :defaults/invalid-store
                "Store flag must have the form <namespace>=<spec>")
    (let [eq-idx (.indexOf ^String spec (int \=))]
      (if (or (neg? eq-idx) (zero? eq-idx) (>= (inc eq-idx) (.length ^String spec)))
        (result/err :defaults/invalid-store
                    (str "Store flag must have the form <namespace>=<spec>, got: " (pr-str spec)))
        (let [ns-str (.trim (subs spec 0 eq-idx))
              val-str (.trim (subs spec (inc eq-idx)))]
          (if (or (empty? ns-str) (empty? val-str))
            (result/err :defaults/invalid-store
                        (str "Store flag namespace and spec must not be blank: " (pr-str spec)))
            (result/ok [ns-str val-str])))))))

(defn- normalize-store-map
  [m]
  (if-not (map? m)
    {}
    (reduce-kv (fn [acc k v]
                 (let [ns-str (if (keyword? k) (name k) (str k))
                       entries (cond
                                 (sequential? v) (vec (remove nil? v))
                                 (some? v) [v]
                                 :else [])]
                   (if (seq entries)
                     (update acc ns-str (fnil into []) entries)
                     (if (contains? acc ns-str) acc (assoc acc ns-str [])))))
               {}
               m)))

(defn witness-store-hints
  "Extracts fallback store/locator hints from `witness` as `{ns-str [specs...]}`."
  [witness]
  (if-not (map? witness)
    {}
    (let [kind (some-> (or (:kind witness) (get witness "kind")) keyword)
          get-field (fn [k] (or (get witness k) (get witness (name k))))
          compact (fn [xs]
                    (->> xs
                         (remove #(or (nil? %) (and (string? %) (empty? %))))
                         distinct
                         vec))]
      (case kind
        :vcs_file
        (let [vcs-ns (or (get-field :vcs) "git")
              hints (compact (concat [(get-field :repo)]
                                     (get-field :remotes)
                                     (get-field :locators)))]
          (if (seq hints) {vcs-ns hints} {}))

        :web_doc
        (let [hints (compact (concat [(get-field :url) (get-field :version_url)]
                                     (get-field :locators)))]
          (if (seq hints) {"web" hints} {}))

        :bibliographic
        (let [hints (compact (concat [(get-field :doi) (get-field :isbn)
                                      (get-field :url) (get-field :version_url)]
                                     (get-field :locators)))]
          (if (seq hints) {"identifiers" hints} {}))

        (let [ns-str (or (get-field :provider) (when kind (name kind)))
              hints (compact (concat [(get-field :repo)
                                      (get-field :thread_uri)
                                      (get-field :url)]
                                     (get-field :locators)))]
          (if (and ns-str (seq hints))
            {ns-str hints}
            {}))))))

(defn merge-layered-stores
  "Merges open layered `stores:` maps in strict precedence order:
  `CLI > user ($XDG_CONFIG_HOME/citena/config.yaml) > project (citena.yaml) > witness hints`.

  Deduplicates entries per namespace while preserving first-seen (highest
  precedence) order. Accepts string or keyword namespace keys and returns a
  string-keyed map `{ns-str [specs...]}`."
  [{:keys [cli-stores user-stores project-stores witness]}]
  (let [layers [(normalize-store-map cli-stores)
                (normalize-store-map user-stores)
                (normalize-store-map project-stores)
                (witness-store-hints witness)]
        all-ns (distinct (mapcat keys layers))]
    (into {}
          (map (fn [ns-str]
                 [ns-str (->> layers
                              (mapcat #(get % ns-str))
                              distinct
                              vec)]))
          all-ns)))

(defn section
  "Returns a top-level section map from shipped defaults, throwing if the
  bundled resource itself is invalid."
  [section-key]
  (let [res (shipped-defaults)]
    (if (result/ok? res)
      (get (:value res) section-key)
      (throw (ex-info "Invalid shipped defaults resource"
                      {:errors (:errors res)})))))
