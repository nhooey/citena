(ns citena.ledger-test
  (:require
   [citena.ledger :as ledger]
   [citena.result :as result]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]))

(def ^:private sha-a (str "sha256:" (apply str (repeat 64 "a"))))
(def ^:private sha-b (str "sha256:" (apply str (repeat 64 "b"))))

(defn- sample-ledger
  []
  {:schema_version 1
   :ledger_id "obs-main"
   :entries [{:id "obs-1"
              :subject "ablation"
              :observed_at "2026-04-01T12:00:00Z"
              :outcome :confirmed
              :artifact_hashes {"skill.md" sha-a}
              :max_age_days 30
              :release_range {:since "1.0.0"
                              :changed_in "1.2.0"
                              :fails_in "2.0.0"}
              :details {:trials 5 :score 0.9}}
             {:id "obs-2"
              :subject "probe"
              :observed_at "2026-02-01"
              :outcome :changed
              :artifact_hashes {"spec.md" sha-a}
              :max_age_days 30
              :release_range {:since "1.5.0"
                              :differs_in "1.8.0"}}
             {:id "obs-3"
              :subject "probe"
              :observed_at "2024-02-29T08:00:00+02:00"
              :outcome :inconclusive
              :artifact_hashes {}}]})

(deftest strict-iso8601-calendar-validation-test
  (testing "accepts valid leap-year date and offset timestamps"
    (is (result/ok? (ledger/parse-iso8601 "2024-02-29")))
    (is (result/ok? (ledger/parse-iso8601 "2026-04-01T12:34:56Z")))
    (is (result/ok? (ledger/parse-iso8601 "2026-04-01T12:34:56.123+02:00"))))

  (testing "rejects impossible real-calendar dates and timestamps"
    (doseq [bad ["2026-02-30"
                 "2026-02-29"
                 "2026-99-99"
                 "2026-04-31"
                 "2026-02-30T12:00:00Z"
                 "2026-13-01T00:00:00Z"
                 "2026-04-01T25:00:00Z"
                 "2026-4-1"
                 "not-a-date"]]
      (is (result/err? (ledger/parse-iso8601 bad)) (pr-str bad))))

  (testing "validate-ledger rejects impossible observed_at and invalid :as-of"
    (let [bad-ledger {:schema_version 1
                      :entries [{:observed_at "2026-02-30"
                                 :outcome :confirmed
                                 :artifact_hashes {}}]}
          res-entry (ledger/validate-ledger bad-ledger)
          res-as-of (ledger/validate-ledger (sample-ledger) {:as-of "2026-02-30"})]
      (is (result/err? res-entry))
      (is (= [:entries 0 :observed_at] (-> res-entry :errors first :path)))
      (is (result/err? res-as-of))
      (is (= :ledger/invalid-as-of (-> res-as-of :errors first :code))))))

(deftest deterministic-as-of-expiration-test
  (testing "without :as-of, age checks are skipped without consulting the clock"
    (let [res (ledger/evaluate-ledger (sample-ledger))]
      (is (result/ok? res))
      (is (nil? (:as_of (:value res))))
      (is (= 0 (get-in (:value res) [:summary :expired])))
      (is (every? #(= :not_checked (:age_status %)) (:entries (:value res))))
      (is (every? #(nil? (:age_days %)) (:entries (:value res))))))

  (testing "with :as-of, flags expired entries deterministically at exact boundary"
    (let [exact-res (ledger/evaluate-ledger (sample-ledger) {:as-of "2026-05-01T12:00:00Z"})
          over-res (ledger/evaluate-ledger (sample-ledger) {:as-of "2026-05-01T12:00:01Z"})
          exact-e1 (first (:entries (:value exact-res)))
          over-e1 (first (:entries (:value over-res)))
          over-e2 (second (:entries (:value over-res)))]
      (is (= :fresh (:age_status exact-e1)))
      (is (false? (:expired? exact-e1)))
      (is (= 30 (:age_days exact-e1)))
      (is (= :expired (:age_status over-e1)))
      (is (true? (:expired? over-e1)))
      (is (some #{:expired} (:flags over-e1)))
      (is (true? (:expired? over-e2)))
      (is (= 2 (get-in (:value over-res) [:summary :expired])))))

  (testing "marks observations after :as-of as :future without marking expired"
    (let [res (ledger/evaluate-ledger (sample-ledger) {:as-of "2026-03-01T00:00:00Z"})
          e1 (first (:entries (:value res)))]
      (is (= :future (:age_status e1)))
      (is (false? (:expired? e1)))
      (is (some #{:future_observation} (:flags e1))))))

(deftest hashes-outcomes-and-release-range-test
  (let [res (ledger/evaluate-ledger (sample-ledger)
                                    {:target-hashes {"skill.md" sha-b}
                                     :target-release "1.3.0"})
        [e1 e2 e3] (:entries (:value res))
        fails-res (ledger/evaluate-ledger (sample-ledger) {:target-release "2.0.0"})
        differs-res (ledger/evaluate-ledger (sample-ledger) {:target-release "1.8.0"})
        incomp-res (ledger/evaluate-ledger (sample-ledger) {:target-release "nightly"})]
    (is (result/ok? res))
    (is (= :drifted (:hash_status e1)))
    (is (= {"skill.md" {:expected sha-a :actual sha-b}} (:mismatched_hashes e1)))
    (is (= :missing (:hash_status e2)))
    (is (= ["spec.md"] (:missing_artifacts e2)))
    (is (= :matched (:hash_status e3)))
    (is (= :changed (get-in e1 [:release :status])))
    (is (= [:changed_in] (get-in e1 [:release :triggered])))
    (is (= :before_since (get-in e2 [:release :status])))
    (is (= :not_checked (get-in e3 [:release :status])))
    (is (= {:total 3
            :confirmed 1
            :changed 1
            :inconclusive 1
            :expired 0
            :hash_drifted 1
            :hash_missing 1
            :release_triggered 1}
           (:summary (:value res))))
    (is (= :fails (get-in (:value fails-res) [:entries 0 :release :status])))
    (is (= [:changed_in :fails_in] (get-in (:value fails-res) [:entries 0 :release :triggered])))
    (is (= :differs (get-in (:value differs-res) [:entries 1 :release :status])))
    (is (= :incomparable (get-in (:value incomp-res) [:entries 0 :release :status]))))

  (testing "flags and counts both hash_drift and missing_artifact when they co-occur"
    (let [co-ledger {:schema_version 1
                     :entries [{:observed_at "2026-04-01"
                                :outcome :confirmed
                                :artifact_hashes {"a.md" sha-a
                                                  "b.md" sha-a}}]}
          res (ledger/evaluate-ledger co-ledger {:target-hashes {"a.md" sha-b}})
          e0 (first (:entries (:value res)))]
      (is (result/ok? res))
      (is (= :drifted (:hash_status e0)))
      (is (= ["b.md"] (:missing_artifacts e0)))
      (is (= [:hash_drift :missing_artifact] (:flags e0)))
      (is (= 1 (get-in (:value res) [:summary :hash_drifted])))
      (is (= 1 (get-in (:value res) [:summary :hash_missing]))))))

(deftest compare-versions-test
  (is (neg? (ledger/compare-versions "1.2.0" "1.10.0")))
  (is (zero? (ledger/compare-versions "v1.2.0+build.1" "1.2.0")))
  (is (zero? (ledger/compare-versions "2.0" "2.0.0")))
  (is (neg? (ledger/compare-versions "1.2.0-alpha.1" "1.2.0-alpha.2")))
  (is (neg? (ledger/compare-versions "1.2.0-beta" "1.2.0")))
  (is (pos? (ledger/compare-versions "2026040112345678901234.0" "1.0")))
  (is (pos? (ledger/compare-versions "1.0.0-99999999999999999999" "1.0.0-1")))
  (doseq [bad ["nightly"
               "1.0.0-alpha..1"
               "1.0.0-"
               "1.0.0-.alpha"
               "1.0.0-alpha."
               "1.0.0+build..1"
               "1.0.0+build."]]
    (is (nil? (ledger/compare-versions bad "1.0.0")) (pr-str bad))))

(deftest ledger-detail-schemas-validation-test
  (let [schemas {"ablation" [:map {:closed true}
                             [:trials [:int {:min 1}]]
                             [:score :double]]}
        ok-res (ledger/evaluate-ledger (sample-ledger) {:ledger-detail-schemas schemas})
        bad-ledger (assoc-in (sample-ledger) [:entries 0 :details :trials] 0)
        bad-res (ledger/evaluate-ledger bad-ledger {:ledger-detail-schemas schemas})
        single-bad (ledger/evaluate-entry (first (:entries bad-ledger))
                                          {:ledger-detail-schemas schemas})
        missing-key-res (ledger/evaluate-ledger (sample-ledger)
                                                {:ledger-detail-schemas {"ablation" :client/MissingDetail}})]
    (is (result/ok? ok-res))
    (is (result/err? bad-res))
    (is (= [:entries 0 :details :trials] (-> bad-res :errors first :path)))
    (is (result/err? single-bad))
    (is (= [:details :trials] (-> single-bad :errors first :path)))
    (is (result/err? missing-key-res))
    (is (= :ledger/unknown-detail-schema (-> missing-key-res :errors first :code)))
    (is (= [:entries 0 :details] (-> missing-key-res :errors first :path)))))

(defspec valid-dates-round-trip-and-expiration-is-monotonic 40
  (prop/for-all [days-elapsed (gen/choose 0 90)
                 max-age (gen/choose 1 60)]
                (let [obs "2026-01-01"
                      as-of-day (.plusDays (java.time.LocalDate/of 2026 1 1) days-elapsed)
                      entry {:observed_at obs
                             :outcome :confirmed
                             :artifact_hashes {}
                             :max_age_days max-age}
                      res (ledger/evaluate-entry entry {:as-of (str as-of-day)})]
                  (and (result/ok? res)
                       (= (> days-elapsed max-age) (:expired? (:value res)))
                       (= days-elapsed (:age_days (:value res)))))))
