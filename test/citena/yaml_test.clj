(ns citena.yaml-test
  (:require
   [citena.defaults :as defaults]
   [citena.result :as result]
   [citena.yaml :as yaml]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]))

(deftest yaml-12-core-schema-scalars-test
  (testing "preserves ISO-8601 dates/timestamps and YAML 1.1 booleans as strings"
    (let [input (str "date: 2026-04-01\n"
                     "timestamp: 2026-04-01T12:34:56Z\n"
                     "on_val: on\n"
                     "off_val: off\n"
                     "yes_val: yes\n"
                     "no_val: no\n"
                     "true_val: true\n"
                     "false_val: false\n")
          res (yaml/parse-string input)]
      (is (result/ok? res))
      (is (= {"date" "2026-04-01"
              "timestamp" "2026-04-01T12:34:56Z"
              "on_val" "on"
              "off_val" "off"
              "yes_val" "yes"
              "no_val" "no"
              "true_val" true
              "false_val" false}
             (:value res))))))

(deftest yaml-vectors-and-plain-maps-test
  (testing "decodes sequences to Clojure vectors and mappings to plain maps"
    (let [res (yaml/parse-string "items:\n  - alpha\n  - beta\nnested:\n  k: v\n")]
      (is (result/ok? res))
      (let [v (:value res)]
        (is (map? v))
        (is (vector? (get v "items")))
        (is (= ["alpha" "beta"] (get v "items")))
        (is (= {"k" "v"} (get v "nested"))))))

  (testing "applies optional key-fn only to string keys"
    (let [res (yaml/parse-string "alpha: 1\n2: two\n" {:key-fn keyword})]
      (is (result/ok? res))
      (is (= {:alpha 1 2 "two"} (:value res))))))

(deftest yaml-rejects-anchors-aliases-merge-and-duplicates-test
  (testing "rejects duplicate keys"
    (let [res (yaml/parse-string "a: 1\na: 2\n")]
      (is (result/err? res))
      (is (= :yaml/duplicate-key (-> res :errors first :code)))))

  (testing "rejects YAML anchors"
    (let [res (yaml/parse-string "a: &anchor 1\n")]
      (is (result/err? res))
      (is (= :yaml/anchor-forbidden (-> res :errors first :code)))))

  (testing "rejects YAML aliases"
    (let [res (yaml/parse-string "a: &anchor [1, 2]\nb: *anchor\n")]
      (is (result/err? res))
      (is (some #{:yaml/alias-forbidden} (map :code (:errors res))))))

  (testing "rejects YAML merge keys"
    (let [res (yaml/parse-string "base:\n  x: 1\nchild:\n  <<: *base\n")]
      (is (result/err? res))
      (is (some #{:yaml/merge-key-forbidden} (map :code (:errors res))))))

  (testing "rejects multiple YAML documents"
    (let [res (yaml/parse-string "a: 1\n---\nb: 2\n")]
      (is (result/err? res))
      (is (= :yaml/parse-error (-> res :errors first :code)))))

  (testing "rejects non-string input"
    (let [res (yaml/parse-string 42)]
      (is (result/err? res))
      (is (= :yaml/invalid-input (-> res :errors first :code))))))

(deftest defaults-load-and-merge-test
  (testing "loads shipped defaults and merges sparse maps while replacing vectors whole"
    (let [base-res (defaults/shipped-defaults)]
      (is (result/ok? base-res))
      (is (= "raw_markdown" (get-in (:value base-res) [:anchor :match_mode])))
      (is (= "https://json-schema.org/draft/2020-12/schema"
             (get-in (:value base-res) [:schema :draft])))
      (let [merged (defaults/resolve-config {:anchor {:match_mode "rendered_text"}
                                             :drift {:fail_on ["context-drift"]}})]
        (is (result/ok? merged))
        (is (= "rendered_text" (get-in (:value merged) [:anchor :match_mode])))
        (is (= 0 (get-in (:value merged) [:anchor :max_aliases])))
        (is (= ["context-drift"] (get-in (:value merged) [:drift :fail_on]))))))

  (testing "accepts string-keyed YAML overrides and fails closed on unknown or malformed config keys"
    (let [ok-res (defaults/resolve-config {"drift" {"strict" false
                                                    "fail_on" ["ambient-update" "quote-drift"]}
                                           "privacy" {"show_private" true}})
          unknown-sec (defaults/resolve-config {"bogus" {"x" 1}})
          unknown-field (defaults/resolve-config {"drift" {"strcit" false}})
          bad-type (defaults/resolve-config {"drift" {"strict" "yes"}})
          bad-fail-on (defaults/resolve-config {"drift" {"fail_on" ["quote_drift"]}})
          non-map (defaults/resolve-config ["not-a-map"])]
      (is (result/ok? ok-res))
      (is (false? (get-in (:value ok-res) [:drift :strict])))
      (is (true? (get-in (:value ok-res) [:privacy :show_private])))
      (is (= :defaults/unknown-key (-> unknown-sec :errors first :code)))
      (is (= :defaults/unknown-key (-> unknown-field :errors first :code)))
      (is (= [:drift :strcit] (-> unknown-field :errors first :path)))
      (is (= :defaults/invalid-value (-> bad-type :errors first :code)))
      (is (= :defaults/invalid-value (-> bad-fail-on :errors first :code)))
      (is (= :defaults/invalid-override (-> non-map :errors first :code))))))

(deftest yaml-bootstrap-defaults-parity-test
  (testing "yaml bootstrap security defaults match resources/citena/defaults.yaml"
    (let [cfg (:value (defaults/shipped-defaults))]
      (is (= {:allow-duplicate-keys? (get-in cfg [:anchor :allow_duplicate_keys])
              :max-aliases (get-in cfg [:anchor :max_aliases])
              :max-code-points (get-in cfg [:limits :max_yaml_code_points])}
             yaml/bootstrap-defaults)))))

(defspec date-strings-never-coerce-to-date 50
  (prop/for-all [y (gen/choose 1970 2099)
                 mo (gen/choose 1 12)
                 d (gen/choose 1 28)]
                (let [iso (format "%04d-%02d-%02d" y mo d)
                      res (yaml/parse-string (str "d: " iso "\n"))]
                  (and (result/ok? res)
                       (string? (get (:value res) "d"))
                       (= iso (get (:value res) "d"))))))

(defspec string-sequences-decode-as-vectors 50
  (prop/for-all [items (gen/vector (gen/elements ["on" "off" "yes" "no" "alpha" "beta"]) 1 8)]
                (let [input (apply str (map #(str "- " % "\n") items))
                      res (yaml/parse-string input)]
                  (and (result/ok? res)
                       (vector? (:value res))
                       (= items (:value res))))))
