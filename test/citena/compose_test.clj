(ns citena.compose-test
  (:require
   [citena.compose :as compose]
   [citena.emit.markdown :as emit-md]
   [citena.result :as result]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]))

(def ^:private linter-handlers
  {:linter_rule
   {:schema [:map {:closed true}
             [:rule_name [:string {:min 1}]]
             [:mode [:enum :omit :rule_name :agent_reason]]]
    :render-markdown (fn [node ctx]
                       (case (:mode node)
                         :omit nil
                         :rule_name (str "- Enforce `" (:rule_name node) "`.")
                         :agent_reason (when-let [r (first (:agent_reasons ctx))]
                                         (str "- " (:text r)))))}})

(deftest heading-rebasing-setext-atx-fenced-code-and-overflow-test
  (let [doc (str "Main Title\n"
                 "==========\n\n"
                 "Sub Title\n"
                 "---------\n\n"
                 "### Using `citena`\n\n"
                 "```bash\n"
                 "# not a heading\n"
                 "## also not a heading\n"
                 "echo ok\n"
                 "```\n\n"
                 "##### Deep\n")]
    (testing "converts Setext headings to ATX past H2, clamps past H6, and leaves fenced # untouched"
      (let [res (compose/rebase-headings doc 2)]
        (is (result/ok? res) (pr-str res))
        (let [out (:value res)]
          (is (string/includes? out "### Main Title"))
          (is (string/includes? out "#### Sub Title"))
          (is (string/includes? out "##### Using `citena`"))
          (is (string/includes? out "```bash\n# not a heading\n## also not a heading\necho ok\n```"))
          (is (string/includes? out "###### Deep")))))

    (testing "strict :overflow :error reports overflow past H6"
      (let [res (compose/rebase-headings doc 2 {:overflow :error})]
        (is (result/err? res))
        (is (= :compose/heading-level-overflow (-> res :errors first :code)))))

    (testing "keeps Setext style at H1/H2 when not shifted past H2 unless :normalize-atx? true"
      (let [kept (:value (compose/rebase-headings "Title\n=====\n" 1))
            normalized (:value (compose/rebase-headings "Title\n=====\n" 1 {:normalize-atx? true}))]
        (is (string/includes? kept "Title\n-----"))
        (is (= "## Title\n" normalized))))))

(deftest quote-slot-interpolation-and-code-preservation-test
  (let [ir-doc {:schema_version 1
                :citations [{:id "c-trans" :source_id "src-1" :mode :transclude}
                            {:id "c-cite" :source_id "src-2" :mode :cite}
                            {:id "c-div" :source_id "src-3" :mode :diverge}]
                :nodes [{:id "p-1"
                         :kind :prose
                         :body (str "Quote: {{ref:c-trans}}\n\n"
                                    "Local prose {{ref:c-cite}} stays clean.\n\n"
                                    "Diverging note {{ref:c-div}} stays clean.\n\n"
                                    "Literal `{{ref:c-trans}}` stays literal.\n\n"
                                    "```md\n"
                                    "{{ref:c-trans}}\n"
                                    "```")}]}
        res (compose/assemble ir-doc {:excerpts {"c-trans" "Exact upstream text."}})]
    (is (result/ok? res) (pr-str res))
    (let [rendered (emit-md/render (:value res))]
      (is (string/includes? rendered "Quote: Exact upstream text."))
      (is (string/includes? rendered "Local prose stays clean."))
      (is (string/includes? rendered "Diverging note stays clean."))
      (is (string/includes? rendered "Literal `{{ref:c-trans}}` stays literal."))
      (is (string/includes? rendered "```md\n{{ref:c-trans}}\n```")))))

(deftest missing-transclude-excerpt-fails-cleanly-test
  (let [ir-doc {:schema_version 1
                :citations [{:id "c-missing" :source_id "src-1" :mode :transclude}]
                :nodes [{:id "p-1"
                         :kind :prose
                         :body "Missing {{ref:c-missing}}."}]}
        res (compose/assemble ir-doc {:excerpts {}})]
    (is (result/err? res))
    (is (= :compose/missing-excerpt (-> res :errors first :code)))))

(deftest leaf-handlers-classifier-and-multilevel-empty-collapse-test
  (let [ir-doc {:schema_version 1
                :nodes [{:id "outer-empty"
                         :kind :section
                         :title "Outer Empty"
                         :children [{:id "inner-empty"
                                     :kind :section
                                     :title "Inner Empty"
                                     :children [{:id "omit-lint"
                                                 :kind :linter_rule
                                                 :rule_name "ruff/E501"
                                                 :mode :omit}
                                                {:id "tier-pruned"
                                                 :kind :prose
                                                 :body "Advanced rule for larger tier."
                                                 :tags ["heavy"]}]}]}
                        {:id "active"
                         :kind :section
                         :title "Active"
                         :children [{:id "rule-name-lint"
                                     :kind :linter_rule
                                     :rule_name "clippy/unwrap_used"
                                     :mode :rule_name
                                     :reasons [{:audience :maintainer
                                                :text "SECRET MAINTAINER NOTE"}]}
                                    {:id "agent-reason-lint"
                                     :kind :linter_rule
                                     :rule_name "shellcheck/SC2086"
                                     :mode :agent_reason
                                     :reasons [{:audience :agent
                                                :text "Quote variables to prevent word splitting."}
                                               {:audience :maintainer
                                                :text "ANOTHER SECRET"}]}]}]}
        classifier (fn [node _ctx]
                     (when (some #{"heavy"} (:tags node))
                       {:disposition :omitted
                        :reason {:audience :maintainer
                                 :text "Omitted in compact tier profile."}}))
        res (compose/assemble ir-doc {:leaf-handlers linter-handlers
                                      :node-classifier classifier
                                      :include-agent-reasons? true})]
    (is (result/ok? res) (pr-str res))
    (let [ctx (:value res)
          md (emit-md/render ctx)
          pruned-rec (first (filter #(= "tier-pruned" (:id %)) (:records ctx)))]
      (is (= ["inner-empty" "outer-empty"] (:collapsed_ids ctx)))
      (is (= ["omit-lint"] (:omitted_by_renderer ctx)))
      (is (not (string/includes? md "Outer Empty")))
      (is (not (string/includes? md "Inner Empty")))
      (is (string/includes? md "# Active"))
      (is (string/includes? md "- Enforce `clippy/unwrap_used`."))
      (is (string/includes? md "- Quote variables to prevent word splitting."))
      (is (not (string/includes? md "SECRET MAINTAINER NOTE")))
      (is (not (string/includes? md "ANOTHER SECRET")))
      (is (= :omitted (:disposition pruned-rec)))
      (is (= "Omitted in compact tier profile." (get-in pruned-rec [:classifier_reason :text]))))))

(deftest inline-agent-reasons-emit-without-maintainer-reasons-test
  (let [ir-doc {:schema_version 1
                :nodes [{:id "p-1"
                         :kind :prose
                         :body "Prefer pure functions."
                         :reasons [{:audience :agent :text "Pure functions avoid hidden state."}
                                   {:audience :maintainer :text "Internal design note."}]}]}
        without-agent (emit-md/render (:value (compose/assemble ir-doc {:include-agent-reasons? false})))
        with-agent (emit-md/render (:value (compose/assemble ir-doc {:include-agent-reasons? true})))]
    (is (not (string/includes? without-agent "Pure functions avoid hidden state.")))
    (is (not (string/includes? without-agent "Internal design note.")))
    (is (string/includes? with-agent "Pure functions avoid hidden state."))
    (is (not (string/includes? with-agent "Internal design note.")))))

(deftest adjacent-non-transclude-slots-merge-without-overlap-test
  (let [cits [{:id "a" :source_id "src-a" :mode :cite}
              {:id "b" :source_id "src-b" :mode :diverge}
              {:id "t" :source_id "src-t" :mode :transclude}]]
    (is (= "See."
           (:value (compose/interpolate-slots "See {{ref:a}} {{ref:b}}." cits {} {}))))
    (is (= "See here."
           (:value (compose/interpolate-slots "See {{ref:a}} {{ref:b}} here." cits {} {}))))
    (is (= "See Q."
           (:value (compose/interpolate-slots "See {{ref:a}} {{ref:b}} {{ref:t}}." cits {"t" "Q"} {}))))
    (is (= "See and."
           (:value (compose/interpolate-slots "See {{ref:a}} and {{ref:b}}." cits {} {}))))))

(deftest assemble-forwards-extension-keys-and-known-refs-test
  (let [ir-doc {:schema_version 1
                :tier "compact"
                :nodes [{:id "p-1"
                         :kind :prose
                         :tier "compact"
                         :body "Quote: {{ref:ext-ref}}."}]}
        res (compose/assemble ir-doc {:extension-keys [:tier]
                                      :known-refs #{"ext-ref"}
                                      :excerpts {"ext-ref" "External quote"}})]
    (is (result/ok? res) (pr-str res))
    (is (string/includes? (emit-md/render (:value res)) "Quote: External quote."))))

(deftest leaf-handler-receives-sanitized-citations-test
  (let [seen (atom nil)
        handlers {:custom_rule
                  {:schema [:map {:closed true}
                            [:label [:string {:min 1}]]]
                   :render-markdown (fn [node _ctx]
                                      (reset! seen node)
                                      (str "- " (:label node)))}}
        ir-doc {:schema_version 1
                :nodes [{:id "r-1"
                         :kind :custom_rule
                         :label "ok"
                         :citations [{:source_id "src-inc"
                                      :mode :cite
                                      :reasons [{:audience :agent :text "Agent cit reason"}
                                                {:audience :maintainer :text "SECRET CIT NOTE"}]}
                                     {:source_id "src-omit"
                                      :mode :cite
                                      :disposition :omitted
                                      :reasons [{:audience :maintainer :text "OMITTED CIT NOTE"}]}]}]}
        res (compose/assemble ir-doc {:leaf-handlers handlers})]
    (is (result/ok? res) (pr-str res))
    (is (= 1 (count (:citations @seen))))
    (is (= "src-inc" (get-in @seen [:citations 0 :source_id])))
    (is (= [{:audience :agent :text "Agent cit reason"}]
           (get-in @seen [:citations 0 :reasons])))))

(deftest titled-combine-and-synthesize-increment-heading-levels-test
  (let [ir-doc {:schema_version 1
                :nodes [{:id "cmb"
                         :kind :combine
                         :title "Combined Rules"
                         :body "# Subheading\n\nIntro."
                         :children [{:id "sec-inner"
                                     :kind :section
                                     :title "Inner Section"
                                     :children [{:id "p-in"
                                                 :kind :prose
                                                 :body "Details."}]}]}
                        {:id "syn"
                         :kind :synthesize
                         :title "Synthesis"
                         :prompt "Summarize."
                         :model "example-model-1"
                         :children [{:id "cmb-in"
                                     :kind :combine
                                     :title "Input Group"
                                     :children [{:id "p-s"
                                                 :kind :prose
                                                 :body "Input line."}]}]}]}
        res (compose/assemble ir-doc {:synth-outputs {"syn" "# Summary Body\n\nDone."}})]
    (is (result/ok? res) (pr-str res))
    (let [md (emit-md/render (:value res))
          synth-input (get-in (:value res) [:synth_nodes 0 :inputs 0 :output])]
      (is (string/includes? md "# Combined Rules\n\n## Subheading\n\nIntro.\n\n## Inner Section"))
      (is (string/includes? md "# Synthesis\n\n## Summary Body\n\nDone."))
      (is (string/starts-with? synth-input "## Input Group\n\nInput line.")))))

(deftest absence-mode-never-transcludes-and-strips-slots-cleanly-test
  (let [cits [{:id "abs-1" :source_id "src-catalog" :mode :absence :verification_status :unsupported}
              {:id "c-1" :source_id "src-doc" :mode :cite}]
        interp (compose/interpolate-slots "Not supported {{ref:abs-1}} in current release {{ref:c-1}}."
                                          cits
                                          {"abs-1" "SHOULD NOT TRANSCLUDE"
                                           "src-catalog" "SHOULD NOT TRANSCLUDE"}
                                          {})
        ir-doc {:schema_version 1
                :nodes [{:id "sec-1"
                         :kind :section
                         :title "Support Matrix"
                         :children [{:id "claim-abs"
                                     :kind :prose
                                     :verification_status :unsupported
                                     :body "Custom hooks are unsupported {{ref:abs-1}}."
                                     :citations [{:id "abs-1"
                                                  :source_id "src-catalog"
                                                  :mode :absence
                                                  :verification_status :unsupported}]}]}]}
        assembled (compose/assemble ir-doc {:excerpts {"abs-1" "EXHAUSTIVE CATALOG TEXT"}})]
    (is (result/ok? interp) (pr-str interp))
    (is (= "Not supported in current release." (:value interp)))
    (is (result/ok? assembled) (pr-str assembled))
    (let [md (emit-md/render (:value assembled))]
      (is (string/includes? md "Custom hooks are unsupported."))
      (is (not (string/includes? md "EXHAUSTIVE CATALOG TEXT")))
      (is (not (string/includes? md "{{ref:abs-1}}"))))))