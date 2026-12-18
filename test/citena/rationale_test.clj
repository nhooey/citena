(ns citena.rationale-test
  (:require
   [citena.privacy :as privacy]
   [citena.rationale :as rationale]
   [citena.result :as result]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]))

(defn- sample-nodes
  []
  [{:id "rule-keep"
    :title "Keep this rule"
    :disposition :included
    :reasons [{:audience :maintainer :text "INTERNAL-M-1 maintainer rationale"}
              {:audience :agent :text "AGENT-1 explain why inline"}]
    :citations [{:source_id "src-1"
                 :mode :cite
                 :maintainer_reasons [{:audience :maintainer :text "INTERNAL-PREEXISTING-M"}]
                 :reasons [{:audience :maintainer :text "INTERNAL-CIT-M citation note"}
                           {:audience :agent :text "AGENT-CIT-1 citation tip"}]}
                {:source_id "src-omitted"
                 :mode :cite
                 :disposition :omitted
                 :reasons [{:audience :maintainer :text "INTERNAL-OMIT-CIT-M omitted citation"}
                           {:audience :agent :text "AGENT-OMIT-CIT-1 hidden"}]}]
    :rejected_alternatives [{:option "Legacy flag"
                             :reasons [{:audience :maintainer :text "INTERNAL-ALT-1 deprecated"}]}]}
   {:id "rule-prune"
    :title "Verbose rule for small models"
    :tags [:small-only]
    :reasons [{:audience :agent :text "AGENT-PRUNED"}]}
   {:id "rule-omitted"
    :title "Author omitted"
    :disposition :omitted
    :reasons [{:audience :maintainer :text "INTERNAL-OMITTED"}]}
   {:id "rule-rejected"
    :title "Author rejected"
    :disposition :rejected
    :reasons [{:audience :maintainer :text "INTERNAL-REJECTED"}]}
   {:id "rule-superseded"
    :title "Author superseded"
    :disposition :superseded
    :reasons [{:audience :maintainer :text "INTERNAL-SUPERSEDED"}]}])

(deftest split-reasons-test
  (testing "partitions maintainer and agent reasons without losing order"
    (let [res (rationale/split-reasons
               [{:audience :maintainer :text "m1"}
                {:audience :agent :text "a1"}
                {:audience :maintainer :text "m2"}])]
      (is (result/ok? res))
      (is (= {:maintainer [{:audience :maintainer :text "m1"}
                           {:audience :maintainer :text "m2"}]
              :agent [{:audience :agent :text "a1"}]}
             (:value res)))))

  (testing "treats nil as empty vectors and rejects invalid audiences"
    (is (= {:maintainer [] :agent []} (:value (rationale/split-reasons nil))))
    (is (result/err? (rationale/split-reasons [{:audience :human :text "bad"}])))))

(deftest partition-nodes-zero-leakage-and-classifier-test
  (let [classifier (fn [node ctx]
                     (when (and (= :frontier (:profile ctx))
                                (some #{:small-only} (:tags node)))
                       {:disposition :omitted
                        :reason {:audience :maintainer
                                 :text "INTERNAL-CLS-OMIT pruned for frontier profile"}}))
        res-default (rationale/partition-nodes (sample-nodes)
                                               {:node-classifier classifier
                                                :ctx {:profile :frontier}})
        res-inline (rationale/partition-nodes (sample-nodes)
                                              {:node-classifier classifier
                                               :ctx {:profile :frontier}
                                               :include-agent-reasons? true})]
    (is (result/ok? res-default))
    (is (result/ok? res-inline))

    (let [{:keys [primary rationale provenance counts]} (:value res-default)
          primary-str (pr-str primary)]
      (testing "excludes non-included nodes and all maintainer/rejected text from primary"
        (is (= ["rule-keep"] (mapv :id primary)))
        (is (= {:included 1 :omitted 2 :rejected 1 :superseded 1} counts))
        (doseq [secret ["INTERNAL-M-1"
                        "INTERNAL-CIT-M"
                        "INTERNAL-PREEXISTING-M"
                        "INTERNAL-OMIT-CIT-M"
                        "src-omitted"
                        "AGENT-OMIT-CIT-1"
                        "INTERNAL-ALT-1"
                        "INTERNAL-CLS-OMIT"
                        "INTERNAL-OMITTED"
                        "INTERNAL-REJECTED"
                        "INTERNAL-SUPERSEDED"
                        "AGENT-1"
                        "AGENT-CIT-1"
                        "AGENT-PRUNED"
                        "rule-prune"
                        "rule-omitted"
                        "rule-rejected"
                        "rule-superseded"]]
          (is (not (.contains primary-str secret)) (str "Leaked into primary: " secret)))
        (is (= ["src-1"] (mapv :source_id (get-in (first primary) [:node :citations])))))

      (testing "routes maintainer reasons, citation reasons, non-included citations, classifier omission reasons, and rejected alternatives to rationale and provenance"
        (let [omitted-ids (set (map :id (:omitted rationale)))
              pruned (some #(when (= "rule-prune" (:id %)) %) (:omitted rationale))
              rationale-str (pr-str rationale)
              provenance-str (pr-str provenance)]
          (is (= #{"rule-prune" "rule-omitted"} omitted-ids))
          (is (= {:audience :maintainer
                  :text "INTERNAL-CLS-OMIT pruned for frontier profile"}
                 (:classifier_reason pruned)))
          (is (= [{:audience :maintainer
                   :text "INTERNAL-CLS-OMIT pruned for frontier profile"}]
                 (:maintainer_reasons pruned)))
          (is (= 1 (count (:included_maintainer_reasons rationale))))
          (is (= 2 (count (:citation_reasons rationale))))
          (is (= ["src-omitted"] (mapv :source_id (:non_included_citations rationale))))
          (is (.contains rationale-str "INTERNAL-CIT-M"))
          (is (.contains rationale-str "INTERNAL-OMIT-CIT-M"))
          (is (.contains provenance-str "INTERNAL-CIT-M"))
          (is (.contains provenance-str "INTERNAL-OMIT-CIT-M"))
          (is (= 1 (count (:rejected_alternatives rationale))))
          (is (= 5 (count (:nodes provenance))))
          (is (map? (privacy/redact-provenance (:value res-default)))))))

    (let [primary-inline (:primary (:value res-inline))
          inline-str (pr-str primary-inline)]
      (testing "exposes agent reasons inline when configured while still stripping maintainer reasons and omitted citations"
        (is (.contains inline-str "AGENT-1"))
        (is (.contains inline-str "AGENT-CIT-1"))
        (is (not (.contains inline-str "INTERNAL-M-1")))
        (is (not (.contains inline-str "INTERNAL-CIT-M")))
        (is (not (.contains inline-str "INTERNAL-PREEXISTING-M")))
        (is (not (.contains inline-str "INTERNAL-OMIT-CIT-M")))
        (is (not (.contains inline-str "AGENT-OMIT-CIT-1")))
        (is (not (.contains inline-str "INTERNAL-ALT-1")))
        (is (= ["src-1"] (mapv :source_id (get-in (first primary-inline) [:node :citations]))))))))

(deftest node-classifier-validation-and-non-resurrection-test
  (testing "never resurrects declared rejected, superseded, or omitted nodes"
    (let [called (atom [])
          resurrect (fn [node _ctx]
                      (swap! called conj (:id node))
                      {:disposition :included})
          res (rationale/partition-nodes
               [{:id "r1" :disposition :rejected}
                {:id "s1" :disposition :superseded}
                {:id "o1" :disposition :omitted}
                {:id "i1" :disposition :included}]
               {:node-classifier resurrect})]
      (is (result/ok? res))
      (is (= ["i1"] @called))
      (is (= ["i1"] (mapv :id (:primary (:value res)))))))

  (testing "rejects invalid classifier disposition or agent-audience classifier reason"
    (is (= :rationale/invalid-classifier-disposition
           (-> (rationale/classify-node {:id "n1"}
                                        {:node-classifier (constantly {:disposition :rejected})})
               :errors first :code)))
    (is (= :rationale/invalid-classifier-reason
           (-> (rationale/classify-node {:id "n1"}
                                        {:node-classifier (constantly {:disposition :omitted
                                                                       :reason {:audience :agent
                                                                                :text "wrong"}})})
               :errors first :code)))))

(deftest partition-nodes-citation-only-maintainer-reason-test
  (let [res (rationale/partition-nodes
             [{:id "cit-only"
               :citations [{:source_id "s1"
                            :mode :cite
                            :disposition :omitted
                            :reasons [{:audience :maintainer :text "ONLY-CIT-M"}]}]}])]
    (is (result/ok? res))
    (is (= [] (get-in (:value res) [:primary 0 :node :citations])))
    (is (= 1 (count (get-in (:value res) [:rationale :included_maintainer_reasons]))))
    (is (= ["s1"] (mapv :source_id (get-in (:value res) [:rationale :non_included_citations]))))
    (is (.contains (pr-str (:provenance (:value res))) "ONLY-CIT-M"))))

(deftest partition-nodes-accepts-map-input-test
  (let [res (rationale/partition-nodes {"b" {:disposition :included}
                                        "a" {:disposition :omitted}})]
    (is (result/ok? res))
    (is (= ["b"] (mapv :id (:primary (:value res)))))
    (is (= ["a"] (mapv :id (:omitted (:rationale (:value res))))))))

(defspec primary-never-leaks-maintainer-reasons-or-non-included-nodes 50
  (prop/for-all [nodes (gen/vector
                        (gen/let [idx gen/small-integer
                                  disp (gen/elements [:included :omitted :rejected :superseded])
                                  m-count (gen/choose 0 3)
                                  a-count (gen/choose 0 2)]
                          {:id (str "node-" idx "-" (name disp))
                           :disposition disp
                           :reasons (into (mapv (fn [j] {:audience :maintainer
                                                         :text (str "MAINT-SECRET-" idx "-" j)})
                                                (range m-count))
                                          (mapv (fn [j] {:audience :agent
                                                         :text (str "AGENT-NOTE-" idx "-" j)})
                                                (range a-count)))})
                        0 15)
                 include-agent? gen/boolean]
                (let [res (rationale/partition-nodes nodes {:include-agent-reasons? include-agent?})
                      primary (:primary (:value res))
                      primary-str (pr-str primary)
                      included-count (count (filter #(= :included (:disposition %)) nodes))]
                  (and (result/ok? res)
                       (= included-count (count primary))
                       (not (.contains primary-str "MAINT-SECRET-"))
                       (every? #(= :included (:disposition %)) primary)))))
