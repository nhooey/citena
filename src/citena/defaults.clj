(ns citena.defaults
  "Loads shipped defaults from `resources/citena/defaults.yaml` and merges
  sparse caller or project overrides."
  (:require
   [citena.result :as result]
   [citena.yaml :as yaml]
   [clojure.java.io :as io]))

(def ^:private defaults-resource "citena/defaults.yaml")

(defn- non-empty-string?
  [x]
  (and (string? x) (pos? (count x))))

(def ^:private valid-match-modes
  #{"raw_markdown" "rendered_text" :raw_markdown :rendered_text})

(def ^:private valid-drift-statuses
  #{"fresh" "ambient-update" "context-drift" "quote-drift" "unanchored"
    :fresh :ambient-update :context-drift :quote-drift :unanchored})

(def ^:private valid-check-modes
  #{"layered" "full" :layered :full})

(def ^:private valid-outer-churn-policies
  #{"report" "suppress" :report :suppress})

(defn- normalize-key
  [k]
  (cond
    (keyword? k) k
    (and (string? k) (pos? (count k))) (keyword k)
    :else nil))

(defn- valid-ignore-span?
  [x]
  (and (map? x)
       (let [norm (reduce-kv (fn [acc k v]
                               (if-let [nk (normalize-key k)]
                                 (assoc acc nk v)
                                 (assoc acc ::invalid true)))
                             {}
                             x)]
         (and (not (::invalid norm))
              (every? #{:start :end :max_chars} (keys norm))
              (non-empty-string? (:start norm))
              (non-empty-string? (:end norm))
              (or (not (contains? norm :max_chars))
                  (pos-int? (:max_chars norm)))))))

(defn- normalize-ignore-span
  [x]
  (reduce-kv (fn [acc k v]
               (assoc acc (normalize-key k) v))
             {}
             x))

(def ^:private profile-field-specs
  {:extends {:pred non-empty-string?
             :desc "must be a non-empty string"}
   :outer_churn {:pred #(contains? valid-outer-churn-policies %)
                 :desc "must be \"report\" or \"suppress\""}
   :html_exclude {:pred #(and (vector? %) (every? non-empty-string? %))
                  :desc "must be a vector of non-empty strings"}
   :html_exclude_extra {:pred #(and (vector? %) (every? non-empty-string? %))
                        :desc "must be a vector of non-empty strings"}
   :ignore_spans {:pred #(and (vector? %) (pos? (count %)) (every? valid-ignore-span? %))
                  :desc "must be a non-empty vector of ignore_span maps (start, end, optional max_chars)"}})

(defn- valid-profile-map?
  [p]
  (and (map? p)
       (every? (fn [[k v]]
                 (let [nk (normalize-key k)
                       spec (when nk (get profile-field-specs nk))]
                   (and (some? spec)
                        ((:pred spec) v))))
               p)))

(defn- valid-profiles-map?
  [m]
  (and (map? m)
       (every? (fn [[k v]]
                 (and (some? (normalize-key k))
                      (valid-profile-map? v)))
               m)))

(defn- normalize-profiles-map
  [m]
  (reduce-kv (fn [acc k v]
               (assoc acc
                      (normalize-key k)
                      (reduce-kv (fn [pa pk pv]
                                   (let [npk (normalize-key pk)]
                                     (assoc pa npk (if (= npk :ignore_spans)
                                                     (mapv normalize-ignore-span pv)
                                                     pv))))
                                 {}
                                 v)))
             {}
             m))

(def ^:private config-spec
  "Closed data-driven validation spec mirroring `resources/citena/defaults.yaml`."
  {:anchor {:allow_duplicate_keys {:pred boolean?
                                   :desc "must be a boolean"}
            :hash_algorithm {:pred #(= "sha256" %)
                             :desc "must be \"sha256\""}
            :match_mode {:pred #(contains? valid-match-modes %)
                         :desc "must be \"raw_markdown\" or \"rendered_text\""}
            :max_aliases {:pred #(and (int? %) (not (neg? %)))
                          :desc "must be a non-negative integer"}}
   :drift {:check_mode {:pred #(contains? valid-check-modes %)
                        :desc "must be \"layered\" or \"full\""}
           :fail_on {:pred #(and (vector? %)
                                 (every? (fn [x] (contains? valid-drift-statuses x)) %))
                     :desc "must be a vector of valid drift statuses (fresh, ambient-update, context-drift, quote-drift, unanchored)"}
           :profiles {:pred valid-profiles-map?
                      :normalize normalize-profiles-map
                      :desc "must be a map of profile names to closed profile maps (extends, outer_churn, html_exclude, html_exclude_extra, ignore_spans)"}
           :show_suppressed {:pred boolean?
                             :desc "must be a boolean"}
           :strict {:pred boolean?
                    :desc "must be a boolean"}
           :watch_gaps {:pred boolean?
                        :desc "must be a boolean"}}
   :emit {:drift_report_filename {:pred non-empty-string?
                                  :desc "must be a non-empty string"}
          :primary_filename {:pred non-empty-string?
                             :desc "must be a non-empty string"}
          :provenance_filename {:pred non-empty-string?
                                :desc "must be a non-empty string"}
          :rationale_filename {:pred non-empty-string?
                               :desc "must be a non-empty string"}
          :schemas_dir {:pred non-empty-string?
                        :desc "must be a non-empty string"}}
   :limits {:max_ast_nodes {:pred pos-int?
                            :desc "must be a positive integer"}
            :max_file_bytes {:pred pos-int?
                             :desc "must be a positive integer"}
            :max_ignore_span_chars {:pred pos-int?
                                    :desc "must be a positive integer"}
            :max_recovery_candidates {:pred pos-int?
                                      :desc "must be a positive integer"}
            :max_yaml_code_points {:pred pos-int?
                                   :desc "must be a positive integer"}}
   :privacy {:redacted_excerpt_placeholder {:pred non-empty-string?
                                            :desc "must be a non-empty string"}
             :redacted_path_placeholder {:pred non-empty-string?
                                         :desc "must be a non-empty string"}
             :show_private {:pred boolean?
                            :desc "must be a boolean"}}
   :schema {:definitions_path {:pred non-empty-string?
                               :desc "must be a non-empty string"}
            :draft {:pred non-empty-string?
                    :desc "must be a non-empty string"}
            :exported_schemas {:pred #(and (vector? %) (every? non-empty-string? %))
                               :desc "must be a vector of non-empty strings"}}
   :synthesis {:lock_path {:pred non-empty-string?
                           :desc "must be a non-empty string"}
               :max_stdout_bytes {:pred pos-int?
                                  :desc "must be a positive integer"}
               :timeout_seconds {:pred pos-int?
                                 :desc "must be a positive integer"}}})

(defn validate-override
  "Validates and normalizes a sparse configuration override map against the
  closed `resources/citena/defaults.yaml` schema, rejecting unknown sections,
  unknown fields, and malformed values."
  [overrides]
  (cond
    (nil? overrides)
    (result/ok nil)

    (not (map? overrides))
    (result/err :defaults/invalid-override
                "Configuration overrides must be a map")

    :else
    (let [{:keys [normalized errors]}
          (reduce-kv
           (fn [state raw-sec raw-fields]
             (let [sec-k (normalize-key raw-sec)
                   sec-spec (when sec-k (get config-spec sec-k))]
               (cond
                 (nil? sec-k)
                 (update state :errors conj
                         (result/error :defaults/unknown-key
                                       (str "Unknown configuration section key: " (pr-str raw-sec))
                                       [raw-sec]))

                 (nil? sec-spec)
                 (update state :errors conj
                         (result/error :defaults/unknown-key
                                       (str "Unknown configuration section: " (name sec-k))
                                       [sec-k]))

                 (not (map? raw-fields))
                 (update state :errors conj
                         (result/error :defaults/invalid-value
                                       (str "Configuration section " (name sec-k) " must be a map")
                                       [sec-k]))

                 :else
                 (let [sec-res
                       (reduce-kv
                        (fn [s2 raw-field v]
                          (let [field-k (normalize-key raw-field)
                                field-spec (when field-k (get sec-spec field-k))]
                            (cond
                              (nil? field-k)
                              (update s2 :errors conj
                                      (result/error :defaults/unknown-key
                                                    (str "Unknown configuration key under " (name sec-k) ": " (pr-str raw-field))
                                                    [sec-k raw-field]))

                              (nil? field-spec)
                              (update s2 :errors conj
                                      (result/error :defaults/unknown-key
                                                    (str "Unknown configuration key " (name sec-k) "." (name field-k))
                                                    [sec-k field-k]))

                              (not ((:pred field-spec) v))
                              (update s2 :errors conj
                                      (result/error :defaults/invalid-value
                                                    (str "Invalid configuration value for " (name sec-k) "." (name field-k) ": " (:desc field-spec))
                                                    [sec-k field-k]))

                              :else
                              (let [norm-fn (:normalize field-spec)
                                    norm-v (if norm-fn (norm-fn v) v)]
                                (assoc-in s2 [:fields field-k] norm-v)))))
                        {:fields {} :errors []}
                        raw-fields)]
                   (-> state
                       (update :errors into (:errors sec-res))
                       (assoc-in [:normalized sec-k] (:fields sec-res)))))))
           {:normalized {} :errors []}
           overrides)]
      (if (seq errors)
        (result/errors errors)
        (result/ok normalized)))))

(defn deep-merge
  "Recursively merges maps while replacing non-map values (including vectors)
  whole."
  [base override]
  (if (and (map? base) (map? override))
    (reduce-kv (fn [acc k v]
                 (assoc acc k (if (contains? acc k)
                                (deep-merge (get acc k) v)
                                v)))
               base
               override)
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

(defn section
  "Returns a top-level section map from shipped defaults, throwing if the
  bundled resource itself is invalid."
  [section-key]
  (let [res (shipped-defaults)]
    (if (result/ok? res)
      (get (:value res) section-key)
      (throw (ex-info "Invalid shipped defaults resource"
                      {:errors (:errors res)})))))
