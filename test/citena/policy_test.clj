(ns citena.policy-test
  (:require
   [citena.defaults :as defaults]
   [citena.policy :as policy]
   [citena.result :as result]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]))

(deftest shipped-profiles-loaded-from-defaults-test
  (let [raw-cfg (:value (defaults/shipped-defaults))
        shipped (policy/shipped-profiles)]
    (is (= #{"static-file" "volatile-web" "volatile-cli"} (set (keys shipped))))
    (is (= :report (get-in shipped ["static-file" :outer_churn])))
    (is (= :suppress (get-in shipped ["volatile-web" :outer_churn])))
    (is (= :suppress (get-in shipped ["volatile-cli" :outer_churn])))
    (is (= "layered" (get-in raw-cfg [:drift :check_mode])))))

(deftest profile-inheritance-and-precedence-test
  (let [catalog-profiles {"docs-base" {:extends "volatile-web"
                                       :html_exclude ["nav.toc" ".copy-button" "time"]}
                          "docs-pricing" {:extends "docs-base"
                                          :html_exclude_extra [".currency-toggle" "time"]}
                          "docs-clean" {:extends "docs-pricing"
                                        :html_exclude []
                                        :outer_churn :report}}
        validated (policy/validate-profiles catalog-profiles)]
    (is (result/ok? validated))
    (let [all-profiles (:value validated)]
      (testing "multi-level extends composes outer_churn and deduplicated html_exclude_extra"
        (let [res (policy/resolve-effective-policy
                   {:all-profiles all-profiles
                    :source-entry {:profile "docs-pricing"}})]
          (is (result/ok? res))
          (is (= {:outer_churn :suppress
                  :html_exclude ["nav.toc" ".copy-button" "time" ".currency-toggle"]}
                 (:value res)))))

      (testing "html_exclude: [] clears inherited exclusions"
        (let [res (policy/resolve-effective-policy
                   {:all-profiles all-profiles
                    :source-entry {:profile "docs-clean"}})]
          (is (result/ok? res))
          (is (= {:outer_churn :report
                  :html_exclude []}
                 (:value res)))))

      (testing "strict precedence: static-file -> profile chain -> SourceEntry.check_policy -> Citation.check_policy"
        (let [res (policy/resolve-effective-policy
                   {:all-profiles all-profiles
                    :source-entry {:profile "docs-base"
                                   :check_policy {:html_exclude_extra [".feedback-banner"]}}
                    :citation {:check_policy {:outer_churn :report
                                              :html_exclude_extra [".local-badge" ".copy-button"]}}})]
          (is (result/ok? res))
          (is (= {:outer_churn :report
                  :html_exclude ["nav.toc" ".copy-button" "time" ".feedback-banner" ".local-badge"]}
                 (:value res)))))

      (testing "SourceEntry or Citation html_exclude replaces inherited list while html_exclude_extra appends"
        (let [res (policy/resolve-effective-policy
                   {:all-profiles all-profiles
                    :source-entry {:profile "docs-base"}
                    :citation {:check_policy {:html_exclude [".only-this"]
                                              :html_exclude_extra [".plus-that"]}}})]
          (is (result/ok? res))
          (is (= {:outer_churn :suppress
                  :html_exclude [".only-this" ".plus-that"]}
                 (:value res))))))))

(deftest profile-validation-errors-test
  (testing "rejects unknown extends alias"
    (let [res (policy/validate-profiles {"bad" {:extends "does-not-exist"}})]
      (is (result/err? res))
      (is (= :graph/unknown-profile (-> res :errors first :code)))
      (is (= [:profiles "bad" :extends] (-> res :errors first :path)))))

  (testing "rejects self-extends cycle with canonical cycle path"
    (let [res (policy/validate-profiles {"self-loop" {:extends "self-loop"}})]
      (is (result/err? res))
      (is (= :graph/profile-cycle (-> res :errors first :code)))
      (is (= ["self-loop" "self-loop"] (-> res :errors first :cycle)))))

  (testing "rejects multi-node extends cycle rotated to lexicographically smallest ID"
    (let [res (policy/validate-profiles {"zeta" {:extends "alpha"}
                                         "alpha" {:extends "mid"}
                                         "mid" {:extends "zeta"}})]
      (is (result/err? res))
      (is (= :graph/profile-cycle (-> res :errors first :code)))
      (is (= ["alpha" "mid" "zeta" "alpha"] (-> res :errors first :cycle)))))

  (testing "rejects invalid CSS selectors inside profile html_exclude and html_exclude_extra"
    (let [res (policy/validate-profiles {"bad-css" {:html_exclude ["div:contains(x)"]}})]
      (is (result/err? res))
      (is (= :schema/invalid-css-selector (-> res :errors first :code))))
    (let [res (policy/validate-profiles {"bad-extra" {:html_exclude_extra ["[data-x~=re]"]}})]
      (is (result/err? res))
      (is (= :schema/invalid-css-selector (-> res :errors first :code)))))

  (testing "resolve-effective-policy fails closed on unknown profile"
    (let [res (policy/resolve-effective-policy {:source-entry {:profile "missing-prof"}})]
      (is (result/err? res))
      (is (= :graph/unknown-profile (-> res :errors first :code)))))

  (testing "overriding static-file without outer_churn preserves shipped :report default and handles extends"
    (let [override-no-churn {"static-file" {:html_exclude ["nav.toc"]}}
          res-default (policy/resolve-effective-policy {:profiles override-no-churn
                                                        :source-entry {}})
          res-explicit (policy/resolve-effective-policy {:profiles override-no-churn
                                                         :source-entry {:profile "static-file"}})
          override-extends {"static-file" {:extends "volatile-web"
                                           :html_exclude [".banner"]}}
          res-extends (policy/resolve-effective-policy {:profiles override-extends
                                                        :source-entry {}})]
      (is (result/ok? res-default) (pr-str res-default))
      (is (= {:outer_churn :report :html_exclude ["nav.toc"]} (:value res-default)))
      (is (result/ok? res-explicit) (pr-str res-explicit))
      (is (= {:outer_churn :report :html_exclude ["nav.toc"]} (:value res-explicit)))
      (is (result/ok? res-extends) (pr-str res-extends))
      (is (= {:outer_churn :suppress :html_exclude [".banner"]} (:value res-extends)))))

  (testing "validate-profiles validates base-profiles (citena.yaml drift.profiles) against :citena/SourceProfile and CSS subset rules"
    (let [bad-base (policy/validate-profiles nil {:site-bad {:html_exclude ["div:contains(x)"]}})
          bad-base-extra (policy/validate-profiles nil {:site-bad {:html_exclude_extra ["[data-x~=re]"]}})]
      (is (result/err? bad-base))
      (is (= :schema/invalid-css-selector (-> bad-base :errors first :code)))
      (is (= [:profiles "site-bad" :html_exclude 0] (-> bad-base :errors first :path)))
      (is (result/err? bad-base-extra))
      (is (= :schema/invalid-css-selector (-> bad-base-extra :errors first :code))))))

(deftest additive-container-exclude-and-extraction-policy-test
  (let [eff-pol {:outer_churn :suppress
                 :html_exclude ["nav.toc" ".copy-button" "time"]}
        base-container {:kind :html_element
                        :selector "article#limits"}
        with-local {:kind :html_element
                    :selector "article#limits"
                    :exclude [".currency-toggle" "time"]}
        opt-out {:kind :html_element
                 :selector "article#limits"
                 :inherit_exclude false}
        opt-out-local {:kind :html_element
                       :selector "article#limits"
                       :inherit_exclude false
                       :exclude [".only-local"]}]
    (is (= ["nav.toc" ".copy-button" "time"]
           (:exclude (policy/effective-container base-container eff-pol))))
    (is (= ["nav.toc" ".copy-button" "time" ".currency-toggle"]
           (:exclude (policy/effective-container with-local eff-pol))))
    (is (not (contains? (policy/effective-container opt-out eff-pol) :exclude)))
    (is (= [".only-local"]
           (:exclude (policy/effective-container opt-out-local eff-pol))))

    (testing "extraction-policy ignores outer_churn but reflects effective html_exclude"
      (is (= (policy/extraction-policy base-container {:outer_churn :suppress :html_exclude ["time"]})
             (policy/extraction-policy base-container {:outer_churn :report :html_exclude ["time"]})))
      (is (not= (policy/extraction-policy base-container eff-pol)
                (policy/extraction-policy opt-out eff-pol)))
      (is (= {} (policy/extraction-policy {:kind :paragraph :index 0} eff-pol))))))

(deftest validate-citation-policy-level2-boundary-test
  (let [suppress-pol {:outer_churn :suppress :html_exclude []}
        report-pol {:outer_churn :report :html_exclude []}]
    (testing "rejects anchored whole-file citations under outer_churn: suppress"
      (doseq [cit [{:span {:exact "x" :match_mode :raw_markdown}}
                   {:hashes {:file_sha256 "sha256:aaa" :quote_sha256 "sha256:bbb"}}
                   {:span {:exact "x" :match_mode :raw_markdown}
                    :hashes {:file_sha256 "sha256:aaa" :quote_sha256 "sha256:bbb"}}]]
        (let [res (policy/validate-citation-policy cit suppress-pol)]
          (is (result/err? res))
          (is (= :graph/suppress-requires-level2-boundary (-> res :errors first :code))))))

    (testing "permits container-scoped, output_scope-scoped, report-policy, and unanchored/snapshot-only citations"
      (is (result/ok? (policy/validate-citation-policy
                       {:container {:kind :html_element :selector "main"}
                        :span {:exact "x" :match_mode :rendered_text}
                        :hashes {:file_sha256 "a"}}
                       suppress-pol)))
      (is (result/ok? (policy/validate-citation-policy
                       {:output_scope {:kind :json_pointer :pointer "/a"}
                        :hashes {:file_sha256 "a"}}
                       suppress-pol)))
      (is (result/ok? (policy/validate-citation-policy
                       {:span {:exact "x" :match_mode :raw_markdown}
                        :hashes {:file_sha256 "a"}}
                       report-pol)))
      (is (result/ok? (policy/validate-citation-policy
                       {:source_id "web-1" :mode :cite}
                       suppress-pol))))))

(def ^:private css-class-gen
  (gen/fmap #(str "." %) (gen/elements ["nav" "toc" "copy" "time" "badge" "banner" "toggle" "footer"])))

(defspec additive-exclusion-preserves-order-dedups-and-respects-opt-out 60
  (prop/for-all [site-ex (gen/vector css-class-gen 0 4)
                 extra-ex (gen/vector css-class-gen 0 3)
                 local-ex (gen/vector css-class-gen 0 3)
                 inherit? gen/boolean]
                (let [pol-res (policy/resolve-effective-policy
                               {:profiles {"site" {:extends "volatile-web"
                                                   :html_exclude site-ex}}
                                :source-entry {:profile "site"
                                               :check_policy (when (seq extra-ex)
                                                               {:html_exclude_extra extra-ex})}})
                      eff-pol (:value pol-res)
                      container (cond-> {:kind :html_element
                                         :selector "main"
                                         :inherit_exclude inherit?}
                                  (seq local-ex) (assoc :exclude local-ex))
                      merged (policy/effective-container container eff-pol)
                      actual (vec (or (:exclude merged) []))
                      expected (if inherit?
                                 (vec (distinct (concat site-ex extra-ex local-ex)))
                                 (vec (distinct local-ex)))]
                  (and (result/ok? pol-res)
                       (= expected actual)
                       (= (count actual) (count (set actual)))))))
