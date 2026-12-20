(ns citena.ledger
  "Pure offline validator and evaluator for 3-state observation ledgers.

  Performs strict real-calendar ISO-8601 parsing via `java.time` with zero
  wall-clock or network dependencies; age expiration runs only when callers
  supply an explicit deterministic `:as-of` ISO-8601 date or timestamp."
  (:require
   [citena.result :as result]
   [citena.schema :as schema]
   [clojure.string :as string]
   [medley.core :as medley])
  (:import
   (java.math BigInteger)
   (java.time Duration LocalDate OffsetDateTime ZoneOffset)
   (java.time.format DateTimeFormatter DateTimeParseException ResolverStyle)))

(def ^:private iso8601-format-re
  #"^\d{4}-\d{2}-\d{2}(?:T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2}))?$")

(def ^:private strict-date-formatter
  (.withResolverStyle (DateTimeFormatter/ofPattern "uuuu-MM-dd")
                      ResolverStyle/STRICT))

(def ^:private strict-offset-datetime-formatter
  (.withResolverStyle DateTimeFormatter/ISO_OFFSET_DATE_TIME
                      ResolverStyle/STRICT))

(def ^:private semver-re
  #"^v?(\d+(?:\.\d+)*)(?:-([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?(?:\+([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?$")

(def ^:private numeric-id-re
  #"^\d+$")

(def ^:private release-bound-flags
  [[:fails_in :release_fails :fails]
   [:differs_in :release_differs :differs]
   [:changed_in :release_changed :changed]])

(defn parse-iso8601
  "Strictly parses an ISO-8601 date (`YYYY-MM-DD`) or offset timestamp
  (`YYYY-MM-DDTHH:MM:SS(.frac)?(Z|±HH:MM)`) against the real proleptic
  Gregorian calendar via `java.time` (`ResolverStyle/STRICT`).

  Rejects non-existent calendar dates such as `2026-02-30`, `2026-02-29`, or
  `2026-99-99`. Returns a `citena.result` holding
  `{:kind :date|:timestamp :instant Instant :raw s}`."
  [s]
  (cond
    (not (string? s))
    (result/err :ledger/invalid-iso8601 "ISO-8601 value must be a string")

    (not (re-matches iso8601-format-re s))
    (result/err :ledger/invalid-iso8601
                (str "Invalid ISO-8601 format: " s))

    (== 10 (count s))
    (try
      (let [ld (LocalDate/parse s strict-date-formatter)]
        (result/ok {:kind :date
                    :instant (.toInstant (.atStartOfDay ld ZoneOffset/UTC))
                    :raw s}))
      (catch DateTimeParseException ex
        (result/err :ledger/invalid-calendar-date
                    (str "Invalid calendar date: " s " (" (.getMessage ex) ")"))))

    :else
    (try
      (let [odt (OffsetDateTime/parse s strict-offset-datetime-formatter)]
        (result/ok {:kind :timestamp
                    :instant (.toInstant odt)
                    :raw s}))
      (catch DateTimeParseException ex
        (result/err :ledger/invalid-calendar-date
                    (str "Invalid calendar timestamp: " s " (" (.getMessage ex) ")"))))))

(defn- parse-version
  [v]
  (when (string? v)
    (when-let [[_ core pre] (re-matches semver-re v)]
      (let [nums (mapv #(BigInteger. ^String %) (string/split core #"\."))
            pre-ids (when pre (vec (string/split pre #"\." -1)))]
        {:core nums
         :pre pre-ids}))))

(defn- compare-pre-id
  [a b]
  (let [a-num? (boolean (re-matches numeric-id-re a))
        b-num? (boolean (re-matches numeric-id-re b))]
    (cond
      (and a-num? b-num?) (compare (BigInteger. ^String a) (BigInteger. ^String b))
      a-num? -1
      b-num? 1
      :else (compare a b))))

(defn- compare-prerelease
  [a b]
  (cond
    (and (nil? a) (nil? b)) 0
    (nil? a) 1
    (nil? b) -1
    :else
    (loop [i 0]
      (let [ha (nth a i nil)
            hb (nth b i nil)]
        (cond
          (and (nil? ha) (nil? hb)) 0
          (nil? ha) -1
          (nil? hb) 1
          :else
          (let [c (compare-pre-id ha hb)]
            (if (zero? c)
              (recur (inc i))
              c)))))))

(defn- compare-core-nums
  [a b]
  (loop [i 0]
    (if (and (>= i (count a)) (>= i (count b)))
      0
      (let [c (compare (nth a i BigInteger/ZERO) (nth b i BigInteger/ZERO))]
        (if (zero? c)
          (recur (inc i))
          c)))))

(defn compare-versions
  "Compares two dotted numeric / SemVer 2.0 version strings (with optional
  leading `v` and ignored `+build` metadata).

  Returns negative/zero/positive integer, or `nil` when either value cannot be
  parsed as a structured version."
  [a b]
  (when-let [pa (parse-version a)]
    (when-let [pb (parse-version b)]
      (let [core-cmp (compare-core-nums (:core pa) (:core pb))]
        (if (zero? core-cmp)
          (compare-prerelease (:pre pa) (:pre pb))
          core-cmp)))))

(defn- resolve-detail-schema
  [ledger-id entry detail-schemas]
  (when (map? detail-schemas)
    (or (when (some? (:id entry)) (get detail-schemas (:id entry)))
        (when (some? (:subject entry)) (get detail-schemas (:subject entry)))
        (when (some? ledger-id) (get detail-schemas ledger-id))
        (get detail-schemas :default))))

(defn- validate-details
  [ledger-id entry detail-schemas registry path]
  (if-let [detail-schema (resolve-detail-schema ledger-id entry detail-schemas)]
    (if (and (keyword? detail-schema)
             (not (contains? registry detail-schema)))
      [(result/error :ledger/unknown-detail-schema
                     (str "Unknown detail schema key: " detail-schema)
                     (conj path :details))]
      (let [details (:details entry)
            res (if (keyword? detail-schema)
                  (schema/validate detail-schema details {:registry registry})
                  (let [ext (assoc registry :citena.ledger/detail detail-schema)]
                    (schema/validate :citena.ledger/detail details {:registry ext})))]
        (if (result/err? res)
          (:errors (result/map-error-path res (conj path :details)))
          [])))
    []))

(defn- validate-as-of
  [opts]
  (if (contains? opts :as-of)
    (let [as-of (:as-of opts)]
      (if (nil? as-of)
        (result/ok nil)
        (let [res (parse-iso8601 as-of)]
          (if (result/err? res)
            (result/errors
             (mapv (fn [e]
                     (-> e
                         (assoc :code :ledger/invalid-as-of
                                :path [:as-of])))
                   (:errors res)))
            res))))
    (result/ok nil)))

(defn- validate-target-release
  [opts]
  (if (and (contains? opts :target-release) (some? (:target-release opts)))
    (let [tr (:target-release opts)]
      (if (and (string? tr) (pos? (count tr)))
        (result/ok tr)
        (result/err :ledger/invalid-target-release
                    "target-release must be a non-empty string"
                    [:target-release])))
    (result/ok nil)))

(defn- compare-artifact-hashes
  [expected target-hashes]
  (if (nil? target-hashes)
    {:hash_status :not_checked
     :mismatched_hashes (sorted-map)
     :missing_artifacts []}
    (let [{:keys [mismatched missing]}
          (reduce (fn [acc artifact]
                    (let [exp-sha (get expected artifact)]
                      (cond
                        (not (contains? target-hashes artifact))
                        (update acc :missing conj artifact)

                        (not= exp-sha (get target-hashes artifact))
                        (assoc-in acc [:mismatched artifact]
                                  {:expected exp-sha
                                   :actual (get target-hashes artifact)})

                        :else acc)))
                  {:mismatched (sorted-map) :missing []}
                  (sort (keys expected)))
          status (cond
                   (seq mismatched) :drifted
                   (seq missing) :missing
                   :else :matched)]
      {:hash_status status
       :mismatched_hashes mismatched
       :missing_artifacts missing})))

(defn- evaluate-release-range
  [release-range target-release]
  (cond
    (or (nil? target-release) (nil? release-range))
    {:status :not_checked
     :triggered []
     :target_release target-release
     :release_range release-range}

    :else
    (let [bound-keys (keep (fn [k] (when (contains? release-range k) k))
                           [:since :changed_in :differs_in :fails_in])
          comparisons (into {}
                            (map (fn [k]
                                   [k (compare-versions target-release (get release-range k))]))
                            bound-keys)]
      (if (some nil? (vals comparisons))
        {:status :incomparable
         :triggered []
         :target_release target-release
         :release_range release-range}
        (let [before-since? (and (contains? comparisons :since)
                                 (neg? (:since comparisons)))
              triggered-bounds (if before-since?
                                 [:before_since]
                                 (into []
                                       (keep (fn [[bound _flag _status]]
                                               (when (and (contains? comparisons bound)
                                                          (not (neg? (get comparisons bound))))
                                                 bound)))
                                       (reverse release-bound-flags)))
              status (cond
                       before-since? :before_since
                       (and (contains? comparisons :fails_in)
                            (not (neg? (:fails_in comparisons)))) :fails
                       (and (contains? comparisons :differs_in)
                            (not (neg? (:differs_in comparisons)))) :differs
                       (and (contains? comparisons :changed_in)
                            (not (neg? (:changed_in comparisons)))) :changed
                       :else :applicable)]
          {:status status
           :triggered triggered-bounds
           :target_release target-release
           :release_range release-range})))))

(defn- evaluate-age
  [observed-parsed as-of-parsed max-age-days]
  (if (nil? as-of-parsed)
    {:age_days nil
     :age_status :not_checked
     :expired? false}
    (let [elapsed (Duration/between (:instant observed-parsed) (:instant as-of-parsed))
          age-days (long (.toDays elapsed))
          age-status (cond
                       (.isNegative elapsed) :future
                       (nil? max-age-days) :not_checked
                       (pos? (.compareTo elapsed (Duration/ofDays (long max-age-days)))) :expired
                       :else :fresh)]
      {:age_days age-days
       :age_status age-status
       :expired? (= :expired age-status)})))

(defn- entry-flags
  [outcome age-status mismatched-hashes missing-artifacts release-status]
  (let [flags (cond-> []
                (= :changed outcome) (conj :outcome_changed)
                (= :inconclusive outcome) (conj :outcome_inconclusive)
                (= :expired age-status) (conj :expired)
                (= :future age-status) (conj :future_observation)
                (seq mismatched-hashes) (conj :hash_drift)
                (seq missing-artifacts) (conj :missing_artifact)
                (= :before_since release-status) (conj :release_before_since)
                (= :changed release-status) (conj :release_changed)
                (= :differs release-status) (conj :release_differs)
                (= :fails release-status) (conj :release_fails)
                (= :incomparable release-status) (conj :release_incomparable))]
    (vec (sort flags))))

(defn- evaluate-validated-entry
  [idx entry observed-parsed as-of-parsed target-hashes target-release]
  (let [{:keys [age_days age_status expired?]}
        (evaluate-age observed-parsed as-of-parsed (:max_age_days entry))
        {:keys [hash_status mismatched_hashes missing_artifacts]}
        (compare-artifact-hashes (:artifact_hashes entry) target-hashes)
        release (evaluate-release-range (:release_range entry) target-release)
        flags (entry-flags (:outcome entry) age_status mismatched_hashes missing_artifacts (:status release))]
    (cond-> (medley/assoc-some {:index idx
                                :observed_at (:observed_at entry)
                                :outcome (:outcome entry)
                                :age_days age_days
                                :age_status age_status
                                :expired? expired?
                                :hash_status hash_status
                                :mismatched_hashes mismatched_hashes
                                :missing_artifacts missing_artifacts
                                :release release
                                :flags flags}
                               :id (:id entry)
                               :subject (:subject entry)
                               :max_age_days (:max_age_days entry))
      (contains? entry :details) (assoc :details (:details entry)))))

(defn validate-ledger
  "Validates a 3-state observation ledger against `:citena/Ledger`, strict
  real-calendar ISO-8601 dates/timestamps, optional caller-typed
  `:ledger-detail-schemas`, and optional deterministic `:as-of`.

  Options:
  - `:ledger-detail-schemas` — map keyed by entry `:id`, `:subject`,
    `:ledger_id`, or `:default` to a Malli schema form or registered keyword.
  - `:registry` — Malli registry map (defaults to `citena.schema/base-registry`).
  - `:as-of` — optional ISO-8601 date or timestamp string (default `nil`)."
  ([ledger]
   (validate-ledger ledger {}))
  ([ledger {:keys [ledger-detail-schemas registry]
            :or {registry (schema/base-registry)}
            :as opts}]
   (let [schema-res (schema/validate :citena/Ledger ledger {:registry registry})
         as-of-res (validate-as-of opts)]
     (if (or (result/err? schema-res) (result/err? as-of-res))
       (result/errors (vec (concat (when (result/err? schema-res) (:errors schema-res))
                                   (when (result/err? as-of-res) (:errors as-of-res)))))
       (let [ledger-id (:ledger_id ledger)
             entry-errs (into []
                              (mapcat (fn [[idx entry]]
                                        (let [entry-path [:entries idx]
                                              date-res (parse-iso8601 (:observed_at entry))
                                              date-errs (if (result/err? date-res)
                                                          (:errors (result/map-error-path date-res (conj entry-path :observed_at)))
                                                          [])
                                              detail-errs (validate-details ledger-id
                                                                            entry
                                                                            ledger-detail-schemas
                                                                            registry
                                                                            entry-path)]
                                          (concat date-errs detail-errs))))
                              (map-indexed vector (:entries ledger)))]
         (if (seq entry-errs)
           (result/errors entry-errs)
           (result/ok ledger)))))))

(defn evaluate-entry
  "Validates and evaluates a single observation entry offline against optional
  `:target-hashes`, `:target-release`, deterministic `:as-of`, and
  `:ledger-detail-schemas`."
  ([entry]
   (evaluate-entry entry {}))
  ([entry {:keys [ledger-id ledger-detail-schemas registry target-hashes]
           :or {registry (schema/base-registry)}
           :as opts}]
   (let [schema-res (schema/validate :citena/ObservationEntry entry {:registry registry})
         as-of-res (validate-as-of opts)
         release-res (validate-target-release opts)
         date-res (when (result/ok? schema-res)
                    (parse-iso8601 (:observed_at entry)))
         detail-errs (when (result/ok? schema-res)
                       (validate-details ledger-id entry ledger-detail-schemas registry []))
         errs (vec (concat (when (result/err? schema-res) (:errors schema-res))
                           (when (result/err? as-of-res) (:errors as-of-res))
                           (when (result/err? release-res) (:errors release-res))
                           (when (and date-res (result/err? date-res))
                             (:errors (result/map-error-path date-res [:observed_at])))
                           detail-errs))]
     (if (seq errs)
       (result/errors errs)
       (result/ok (evaluate-validated-entry 0
                                            entry
                                            (:value date-res)
                                            (:value as-of-res)
                                            target-hashes
                                            (:value release-res)))))))

(defn- summarize-entries
  [evaluated]
  (let [outcomes (frequencies (map :outcome evaluated))]
    {:total (count evaluated)
     :confirmed (get outcomes :confirmed 0)
     :changed (get outcomes :changed 0)
     :inconclusive (get outcomes :inconclusive 0)
     :expired (count (filter :expired? evaluated))
     :hash_drifted (count (filter #(seq (:mismatched_hashes %)) evaluated))
     :hash_missing (count (filter #(seq (:missing_artifacts %)) evaluated))
     :release_triggered (count (filter #(contains? #{:changed :differs :fails}
                                                   (get-in % [:release :status]))
                                       evaluated))}))

(defn evaluate-ledger
  "Validates and evaluates an entire 3-state observation ledger offline with
  zero wall-clock or network dependencies.

  Options:
  - `:as-of` — optional deterministic ISO-8601 date or timestamp string
    (default `nil`, skipping age expiration checks).
  - `:target-hashes` — optional map `{artifact sha256}` to compare against each
    entry's `:artifact_hashes`.
  - `:target-release` — optional release version string evaluated against each
    entry's `:release_range`.
  - `:ledger-detail-schemas` — optional map keyed by entry `:id`, `:subject`,
    `:ledger_id`, or `:default` to a Malli schema form or registered keyword.
  - `:registry` — optional Malli registry map."
  ([ledger]
   (evaluate-ledger ledger {}))
  ([ledger {:keys [ledger-detail-schemas registry target-hashes]
            :or {registry (schema/base-registry)}
            :as opts}]
   (let [schema-res (schema/validate :citena/Ledger ledger {:registry registry})
         as-of-res (validate-as-of opts)
         release-res (validate-target-release opts)]
     (if (or (result/err? schema-res)
             (result/err? as-of-res)
             (result/err? release-res))
       (result/errors (vec (concat (when (result/err? schema-res) (:errors schema-res))
                                   (when (result/err? as-of-res) (:errors as-of-res))
                                   (when (result/err? release-res) (:errors release-res)))))
       (let [ledger-id (:ledger_id ledger)
             as-of-parsed (:value as-of-res)
             target-release (:value release-res)
             outcome (reduce
                      (fn [acc [idx entry]]
                        (let [entry-path [:entries idx]
                              date-res (parse-iso8601 (:observed_at entry))
                              detail-errs (validate-details ledger-id
                                                            entry
                                                            ledger-detail-schemas
                                                            registry
                                                            entry-path)]
                          (if (or (result/err? date-res) (seq detail-errs))
                            (update acc :errors into
                                    (concat (when (result/err? date-res)
                                              (:errors (result/map-error-path date-res (conj entry-path :observed_at))))
                                            detail-errs))
                            (update acc :evaluated conj
                                    (evaluate-validated-entry idx
                                                              entry
                                                              (:value date-res)
                                                              as-of-parsed
                                                              target-hashes
                                                              target-release)))))
                      {:errors [] :evaluated []}
                      (map-indexed vector (:entries ledger)))]
         (if (seq (:errors outcome))
           (result/errors (:errors outcome))
           (let [evaluated (:evaluated outcome)]
             (result/ok (medley/assoc-some {:as_of (:raw as-of-parsed)
                                            :target_release target-release
                                            :entries evaluated
                                            :summary (summarize-entries evaluated)}
                                           :ledger_id ledger-id)))))))))
