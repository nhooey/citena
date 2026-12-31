(ns citena.policy-test
  (:require
   [citena.anchor :as anchor]
   [citena.api :as api]
   [citena.defaults :as defaults]
   [citena.policy :as policy]
   [citena.result :as result]
   [citena.schema :as schema]
   [clojure.string :as string]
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
    (is (= "layered" (get-in raw-cfg [:drift :check_mode])))
    (is (= false (get-in raw-cfg [:drift :show_suppressed])))
    (is (= 128 (get-in raw-cfg [:limits :max_ignore_span_chars])))))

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
                       {:output_scope {:kind :border_section :start "a" :end "b"}
                        :hashes {:file_sha256 "a"}}
                       suppress-pol)))
      (is (result/ok? (policy/validate-citation-policy
                       {:span {:exact "x" :match_mode :raw_markdown}
                        :hashes {:file_sha256 "a"}}
                       report-pol)))
      (is (result/ok? (policy/validate-citation-policy
                       {:source_id "web-1" :mode :cite}
                       suppress-pol))))

    (testing "rejects output_scope + span without container under outer_churn: suppress while allowing ignore_spans under outer_churn: report"
      (let [scope-plus-span {:output_scope {:kind :border_section :start "Flags:\n" :end "\nEnd"}
                             :span {:exact "--strict" :match_mode :raw_markdown}
                             :hashes {:file_sha256 "sha256:aaa" :quote_sha256 "sha256:bbb"}}
            sup-res (policy/validate-citation-policy scope-plus-span suppress-pol)
            ign-pol {:outer_churn :report
                     :html_exclude []
                     :ignore_spans [{:start "(" :end ")"}]}]
        (is (false? (policy/hash-verified-level2-boundary? scope-plus-span)))
        (is (result/err? sup-res))
        (is (= :graph/suppress-requires-level2-boundary (-> sup-res :errors first :code)))
        (is (result/ok? (policy/validate-citation-policy scope-plus-span ign-pol)))))))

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

(deftest ignore-spans-policy-validation-and-scrubbing-test
  (testing "ignore_spans inherits via list-replace semantics and updates extraction-policy"
    (let [profiles {"base" {:extends "volatile-web"
                            :ignore_spans [{:start "(a " :end ")" :max_chars 32}]}
                    "child" {:extends "base"
                             :ignore_spans [{:start "(b " :end ")" :max_chars 24}]}}
          all-res (policy/validate-profiles profiles)]
      (is (result/ok? all-res))
      (let [eff-base (:value (policy/resolve-effective-policy
                              {:all-profiles (:value all-res)
                               :source-entry {:profile "base"}}))
            eff-child (:value (policy/resolve-effective-policy
                               {:all-profiles (:value all-res)
                                :source-entry {:profile "child"}}))
            eff-cit (:value (policy/resolve-effective-policy
                             {:all-profiles (:value all-res)
                              :source-entry {:profile "base"}
                              :citation {:check_policy {:ignore_spans [{:start "[" :end "]"}]}}}))
            container {:kind :html_element :selector "main"}]
        (is (= [{:start "(a " :end ")" :max_chars 32}] (:ignore_spans eff-base)))
        (is (= [{:start "(b " :end ")" :max_chars 24}] (:ignore_spans eff-child)))
        (is (= [{:start "[" :end "]"}] (:ignore_spans eff-cit)))
        (is (not= (policy/extraction-policy container eff-base)
                  (policy/extraction-policy container eff-child))))))

  (testing "rejects max_chars exceeding limits.max_ignore_span_chars across validate-profiles, resolve-effective-policy, validate-citation-policy, and scrub-volatile-spans"
    (let [over-rule [{:start "(r " :end ")" :max_chars 129}]]
      (is (= :policy/ignore-span-max-chars-exceeded
             (-> (policy/validate-profiles {"bad" {:ignore_spans over-rule}}) :errors first :code)))
      (is (= :policy/ignore-span-max-chars-exceeded
             (-> (policy/resolve-effective-policy
                  {:source-entry {:check_policy {:ignore_spans over-rule}}})
                 :errors first :code)))
      (is (= :policy/ignore-span-max-chars-exceeded
             (-> (policy/validate-citation-policy
                  {:container {:kind :paragraph :index 0} :span {:exact "x" :match_mode :raw_markdown}}
                  {:outer_churn :report :ignore_spans over-rule})
                 :errors first :code)))
      (is (= :policy/ignore-span-max-chars-exceeded
             (-> (policy/scrub-volatile-spans "hello (r x)" over-rule) :errors first :code)))
      ;; Custom cap override is respected.
      (is (result/ok? (policy/scrub-volatile-spans "hello (r x)" over-rule {:max-ignore-span-chars 256})))))

  (testing "rejects ignore_spans on whole-file anchored citations lacking a Level 2 boundary"
    (let [pol {:outer_churn :report
               :html_exclude []
               :ignore_spans [{:start "(" :end ")"}]}]
      (is (= :graph/ignore-spans-requires-level2-boundary
             (-> (policy/validate-citation-policy
                  {:span {:exact "x" :match_mode :raw_markdown}
                   :hashes {:file_sha256 "sha256:aaa" :quote_sha256 "sha256:bbb"}}
                  pol)
                 :errors first :code)))
      ;; Unanchored witness remains valid.
      (is (result/ok? (policy/validate-citation-policy {:source_id "w" :mode :cite} pol)))
      ;; Container-scoped and output_scope-scoped citations remain valid.
      (is (result/ok? (policy/validate-citation-policy
                       {:container {:kind :html_element :selector "main"}
                        :span {:exact "x" :match_mode :rendered_text}}
                       pol)))
      (is (result/ok? (policy/validate-citation-policy
                       {:output_scope {:kind :border_section :start "a" :end "b"}
                        :hashes {:file_sha256 "sha256:aaa"}}
                       pol)))))

  (testing "scrub-volatile-spans enforces single-paragraph bounds, inclusive max_chars, visible sentinel, rule order, and fail-closed empty kernel"
    (let [rule [{:start "(page rendered " :end " UTC)" :max_chars 48}]
          ok-res (policy/scrub-volatile-spans
                  "Context limit is 200k tokens (page rendered 2026-12-20 15:04 UTC)."
                  rule)
          exact-bound-text "Alpha (12345) beta"
          exact-ok (policy/scrub-volatile-spans exact-bound-text [{:start "(" :end ")" :max_chars 7}])
          over-by-one (policy/scrub-volatile-spans exact-bound-text [{:start "(" :end ")" :max_chars 6}])
          unclosed (policy/scrub-volatile-spans "Alpha (page rendered 2026-12-20 never closes" rule)
          cross-para (policy/scrub-volatile-spans
                      "First (page rendered 2026\n\nSecond 15:04 UTC) end"
                      rule)
          cross-para-then-ok (policy/scrub-volatile-spans
                              "First (unclosed\n\nSecond (ok) end"
                              [{:start "(" :end ")" :max_chars 16}])
          flanking (policy/scrub-volatile-spans "wordA(ts)wordB" [{:start "(" :end ")" :max_chars 16}])
          emoji-text "Hi (😀😀😀) bye" ;; 5 code points: '(' + 3 emoji + ')'
          emoji-ok (policy/scrub-volatile-spans emoji-text [{:start "(" :end ")" :max_chars 5}])
          emoji-over (policy/scrub-volatile-spans emoji-text [{:start "(" :end ")" :max_chars 4}])
          empty-kernel (policy/scrub-volatile-spans
                        "  (page rendered 2026-12-20 15:04 UTC)  "
                        rule)
          multi-rules (policy/scrub-volatile-spans
                       "Build [rev=abc] on (page rendered 2026-12-20 UTC)."
                       [{:start "[rev=" :end "]" :max_chars 16}
                        {:start "(page rendered " :end " UTC)" :max_chars 48}])]
      (is (result/ok? ok-res))
      (is (= "Context limit is 200k tokens [citena:volatile]." (:text (:value ok-res))))
      (is (= [{:start "(page rendered " :end " UTC)" :max_chars 48 :matches 1}]
             (:rule-counts (:value ok-res))))
      (is (= "Alpha [citena:volatile] beta" (:text (:value exact-ok))))
      (is (= exact-bound-text (:text (:value over-by-one))))
      (is (= 0 (get-in over-by-one [:value :rule-counts 0 :matches])))
      (is (= "Alpha (page rendered 2026-12-20 never closes" (:text (:value unclosed))))
      (is (= "First (page rendered 2026\n\nSecond 15:04 UTC) end" (:text (:value cross-para))))
      (is (= "First (unclosed\n\nSecond [citena:volatile] end" (:text (:value cross-para-then-ok))))
      (is (= "wordA[citena:volatile]wordB" (:text (:value flanking))))
      (is (= "Hi [citena:volatile] bye" (:text (:value emoji-ok))))
      (is (= emoji-text (:text (:value emoji-over))))
      (is (result/err? empty-kernel))
      (is (= :anchor/invalid-container (-> empty-kernel :errors first :code)))
      (is (= "Build [citena:volatile] on [citena:volatile]." (:text (:value multi-rules))))
      (is (= [1 1] (mapv :matches (:rule-counts (:value multi-rules))))))))

(defspec scrub-volatile-spans-never-crosses-paragraphs-and-preserves-surrounding-prose 60
  (prop/for-all [before (gen/not-empty gen/string-alphanumeric)
                 volatile-a (gen/not-empty gen/string-alphanumeric)
                 volatile-b (gen/not-empty gen/string-alphanumeric)
                 after (gen/not-empty gen/string-alphanumeric)]
                (let [rule [{:start "(ts:" :end ")" :max_chars 64}]
                      txt-a (str before " (ts:" volatile-a ") " after)
                      txt-b (str before " (ts:" volatile-b ") " after)
                      ra (policy/scrub-volatile-spans txt-a rule)
                      rb (policy/scrub-volatile-spans txt-b rule)
                      cross-txt (str before " (ts:" volatile-a "\n\n" volatile-b ") " after)
                      rc (policy/scrub-volatile-spans cross-txt rule)]
                  (and (result/ok? ra)
                       (result/ok? rb)
                       (= (:text (:value ra)) (:text (:value rb)))
                       (= (str before " [citena:volatile] " after) (:text (:value ra)))
                       (result/ok? rc)
                       (= cross-txt (:text (:value rc)))))))

(deftest verification-policy-gates-and-custom-checks-test
  (let [base-graph
        {:sources
         {"pub-git" {:witness {:witness_id "w-pub"
                               :kind :vcs_file
                               :repo "https://example.org/repo.git"
                               :rev "0123456789abcdef"
                               :path "docs/spec.md"}}
          "ci-ok" {:witness {:witness_id "w-ci-ok"
                             :kind :ci_run
                             :repo "https://github.com/org/repo"
                             :run_id 101
                             :attestation {:tier :ci_logged
                                           :run_url "https://github.com/org/repo/actions/runs/101"
                                           :workflow "ci.yml"
                                           :commit "0123456789abcdef"}}}
          "exp-low" {:witness {:witness_id "w-exp-low"
                               :kind :experiment
                               :experiment_id "exp-1"
                               :observed_at "2026-12-20T00:00:00Z"
                               :attestation {:tier :local_claimed
                                             :observed_at "2026-12-20T00:00:00Z"}}}
          "priv-local" {:witness {:witness_id "w-priv"
                                  :kind :local_file
                                  :path "/secret/private-notes.md"}}}}]
    (testing "require_public, min_attestation, and forbid_unused_witnesses emit deterministic sorted findings"
      (let [res (policy/evaluate-policies
                 base-graph
                 {:summary {:total 0 :failed 0} :results []}
                 []
                 {:config {:policy {:require_public true
                                    :min_attestation :ci_logged
                                    :forbid_unused_witnesses true}}
                  :unused-witnesses [{:source_id "pub-git" :witness_id "w-pub" :kind :vcs_file}]
                  :strict? false})]
        (is (result/ok? res))
        (is (true? (:failed? (:value res))))
        (is (= [:policy/attestation-below-minimum
                :policy/non-public-witness
                :policy/unused-witness]
               (mapv :code (:findings (:value res)))))
        (is (every? #(= :error (:severity %)) (:findings (:value res))))))

    (testing "unused witnesses are :warning by default, passing non-strict and failing --strict"
      (let [non-strict (policy/evaluate-policies
                        base-graph {} []
                        {:unused-witnesses [{:source_id "pub-git" :witness_id "w-pub"}]
                         :strict? false})
            strict (policy/evaluate-policies
                    base-graph {} []
                    {:unused-witnesses [{:source_id "pub-git" :witness_id "w-pub"}]
                     :strict? true})]
        (is (result/ok? non-strict))
        (is (false? (:failed? (:value non-strict))))
        (is (= [:warning] (mapv :severity (:findings (:value non-strict)))))
        (is (result/ok? strict))
        (is (true? (:failed? (:value strict))))))

    (testing "custom :policy-checks receive immutable opts, support :error/:warning/:info, and scrub private paths"
      (let [seen-opts (atom nil)
            check-fn (fn [_graph _drift _ledgers opts]
                       (reset! seen-opts opts)
                       [{:code :custom/info-note
                         :severity :info
                         :message "Info touching /secret/private-notes.md"
                         :path [:sources "priv-local"]}
                        {:code :custom/warn-note
                         :severity :warning
                         :message "Warn about /secret/private-notes.md"
                         :details {:raw_path "/secret/private-notes.md"}}])
            non-strict (policy/evaluate-policies
                        base-graph {} []
                        {:unused-witnesses []
                         :config {:policy {:require_public false}}
                         :strict? false
                         :policy-checks [check-fn]})
            strict (policy/evaluate-policies
                    base-graph {} []
                    {:strict? true
                     :policy-checks [check-fn]})
            unredacted (policy/evaluate-policies
                        base-graph {} []
                        {:show-private true
                         :strict? false
                         :policy-checks [check-fn]})]
        (is (= #{:unused-witnesses :config :strict?} (set (keys @seen-opts))))
        (is (result/ok? non-strict))
        (is (false? (:failed? (:value non-strict))))
        (is (= [:warning :info] (mapv :severity (:findings (:value non-strict)))))
        (is (not (string/includes? (pr-str (:findings (:value non-strict))) "/secret/private-notes.md")))
        (is (string/includes? (pr-str (:findings (:value non-strict))) "[redacted-local-file]"))
        (is (true? (:failed? (:value strict))))
        (is (string/includes? (pr-str (:findings (:value unredacted))) "/secret/private-notes.md"))))

    (testing "malformed custom findings fail closed with :policy/invalid-finding"
      (let [bad-shape (policy/evaluate-policies
                       base-graph {} []
                       {:policy-checks [(fn [_ _ _ _]
                                          [{:code :custom/bad
                                            :severity :critical
                                            :message "invalid severity"}])]})
            extra-key (policy/evaluate-policies
                       base-graph {} []
                       {:policy-checks [(fn [_ _ _ _]
                                          [{:code :custom/bad
                                            :severity :error
                                            :message "extra"
                                            :unexpected true}])]})
            non-seq (policy/evaluate-policies
                     base-graph {} []
                     {:policy-checks [(fn [_ _ _ _] {:not :a-seq})]})]
        (is (= :policy/invalid-finding (-> bad-shape :errors first :code)))
        (is (= :policy/invalid-finding (-> extra-key :errors first :code)))
        (is (= :policy/invalid-finding (-> non-seq :errors first :code)))))

    (testing "custom :policy-checks returning zero findings cannot suppress quote_drift or graph errors"
      (let [doc "# Spec\n\nOriginal quote here.\n"
            c {:kind :paragraph :heading_path ["spec"] :index 0}
            s {:exact "Original quote" :match_mode :raw_markdown}
            h (:hashes (:value (anchor/resolve-anchor doc {:container c :span s})))
            proj {:sources {:schema_version 1
                            :sources {"g" {:witness {:witness_id "w-g"
                                                     :kind :vcs_file
                                                     :repo "https://example.org/r.git"
                                                     :rev "0123456789abcdef"
                                                     :path "spec.md"}}}}
                  :citations {:schema_version 1
                              :citations [{:source_id "g"
                                           :path "spec.md"
                                           :mode :cite
                                           :container c
                                           :span s
                                           :hashes h}]}}
            drifted (api/verify proj
                                {:source-store {"g" {"spec.md" "# Spec\n\nMutated quote here.\n"}}
                                 :policy-checks [(fn [_ _ _ _] [])]})]
        (is (result/ok? drifted))
        (is (false? (get-in drifted [:value :passed])))
        (is (= 1 (get-in drifted [:value :exit_code])))
        (is (some #{:quote_drift} (get-in drifted [:value :failures])))))

    (testing "public-only-findings rejects local_file, private, copyrighted, and non-public visibility (including non-keyword)"
      (let [bad-g {:sources {"pub" {:witness {:witness_id "w-pub" :kind :web_doc :url "https://example.org/ok"}}
                             "loc" {:witness {:witness_id "w-loc" :kind :local_file :path "/secret/a.md"}}
                             "prv" {:witness {:witness_id "w-prv" :kind :web_doc :url "https://example.org/p" :private true}}
                             "vis" {:witness {:witness_id "w-vis" :kind :web_doc :url "https://example.org/v" :visibility :private}}
                             "vis-int" {:witness {:witness_id "w-vis-int" :kind :web_doc :url "https://example.org/vi" :visibility 42}}
                             "cpy" {:witness {:witness_id "w-cpy" :kind :bibliographic :title "Book" :visibility :copyrighted}}}}
            bad-findings (policy/public-only-findings bad-g)
            ok-findings (policy/public-only-findings
                         {:sources {"pub" (get-in bad-g [:sources "pub"])
                                    "explicit" {:witness {:witness_id "w-exp"
                                                          :kind :web_doc
                                                          :visibility :public
                                                          :url "https://example.org/exp"}}}})]
        (is (= 5 (count bad-findings)))
        (is (every? #(= :policy/non-public-witness (:code %)) bad-findings))
        (is (not (string/includes? (pr-str bad-findings) "/secret/a.md")))
        (is (empty? ok-findings))))

    (testing "closed PolicyConfig and PolicyFinding Malli schemas validate cleanly"
      (is (result/ok? (schema/validate :citena/PolicyConfig
                                       {:require_public true
                                        :min_attestation :ci_logged
                                        :forbid_unused_witnesses false})))
      (is (result/err? (schema/validate :citena/PolicyConfig
                                        {:require_public true
                                         :unknown_key true})))
      (is (result/ok? (schema/validate :citena/PolicyFinding
                                       {:code :policy/custom-check
                                        :severity :warning
                                        :message "Custom warning"
                                        :path [:sources "s1"]})))
      (is (result/err? (schema/validate :citena/PolicyFinding
                                        {:code :unqualified
                                         :severity :warning
                                         :message "Bad code"}))))))
