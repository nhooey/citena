(ns citena.synth-test
  (:require
   [citena.hash :as hash]
   [citena.result :as result]
   [citena.synth :as synth]
   [citena.yaml :as yaml]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]))

(def ^:private sample-node
  {:node_id "summary-1"
   :prompt "Summarize rules concisely."
   :model "example-model-1"
   :params {:temperature 0 :top_p 1.0}
   :inputs [{:id "r-1" :output "Keep core logic pure."}
            {:id "r-2" :output "Push I/O to the shell."}]
   :source_ids ["src-private"]
   :witness_ids ["w-private"]})

(def ^:private sample-sources
  {"src-private"
   {:witness {:witness_id "w-private"
              :kind :local_file
              :path "private/secret-notes.md"}}})

(defspec rfc8785-hashes-invariant-to-map-key-order-and-numeric-form 40
  (prop/for-all [temp (gen/choose 0 2)
                 top-p (gen/elements [1 1.0])
                 reversed? gen/boolean]
                (let [p1 (if reversed?
                           {:top_p top-p :temperature (double temp)}
                           {:temperature temp :top_p (double top-p)})
                      p2 {:temperature temp :top_p 1}
                      h1 (synth/compute-node-hashes (assoc sample-node :params p1))
                      h2 (synth/compute-node-hashes (assoc sample-node :params p2))]
                  (and (= (:config_hash h1) (:config_hash h2))
                       (= (:input_hash h1) (:input_hash h2))
                       (= (:prompt_hash h1) (:prompt_hash h2))))))

(deftest all-six-lock-states-and-offline-resolution-test
  (let [runner (fn [{:keys [node-id]}]
                 (str "Locked summary for " node-id "."))
        init-res (synth/run-synthesis [sample-node] nil runner {:sources sample-sources})]
    (is (result/ok? init-res) (pr-str init-res))
    (let [fresh-lock (get-in init-res [:value :lock])
          lock-yaml-res (synth/canonical-lock-yaml fresh-lock)
          lock-yaml (:value lock-yaml-res)]
      (is (result/ok? lock-yaml-res) (pr-str lock-yaml-res))
      (is (result/ok? (yaml/parse-string lock-yaml)))
      (testing "fresh lock resolves offline and never leaks private path or raw input"
        (let [verify-res (synth/verify-lock [sample-node] fresh-lock {:sources sample-sources})]
          (is (result/ok? verify-res))
          (is (true? (get-in verify-res [:value :fresh])))
          (is (= :fresh (get-in verify-res [:value :results 0 :status])))
          (is (= {"summary-1" "Locked summary for summary-1."}
                 (get-in verify-res [:value :outputs])))
          (is (not (string/includes? lock-yaml "private/secret-notes.md")))
          (is (not (string/includes? lock-yaml "Keep core logic pure.")))
          (is (true? (get-in fresh-lock [:entries "summary-1" :redacted])))))

      (testing "missing_lock status when entry absent"
        (let [v (:value (synth/verify-lock [sample-node] (synth/empty-lock)))]
          (is (false? (:fresh v)))
          (is (= :missing_lock (get-in v [:results 0 :status])))))

      (testing "stale_inputs status when ordered child output changes"
        (let [changed (assoc sample-node :inputs [{:id "r-1" :output "Changed rule."}])
              v (:value (synth/verify-lock [changed] fresh-lock))]
          (is (= :stale_inputs (get-in v [:results 0 :status])))
          (is (empty? (:outputs v)))))

      (testing "stale_prompt status when prompt changes"
        (let [changed (assoc sample-node :prompt "Different prompt.")
              v (:value (synth/verify-lock [changed] fresh-lock))]
          (is (= :stale_prompt (get-in v [:results 0 :status])))))

      (testing "stale_config status when model or params change"
        (let [changed (assoc sample-node :model "example-model-2")
              v (:value (synth/verify-lock [changed] fresh-lock))]
          (is (= :stale_config (get-in v [:results 0 :status])))))

      (testing "corrupt_output status when locked output bytes are tampered"
        (let [tampered (assoc-in fresh-lock [:entries "summary-1" :output] "Tampered text.")
              v (:value (synth/verify-lock [sample-node] tampered))]
          (is (= :corrupt_output (get-in v [:results 0 :status])))
          (is (empty? (:outputs v))))))))

(deftest plan-synthesis-redacts-private-diffs-test
  (let [public-node (dissoc sample-node :source_ids :witness_ids)
        private-plan (:value (synth/plan-synthesis [sample-node]
                                                   (synth/empty-lock)
                                                   {:sources sample-sources
                                                    :previous-inputs {"summary-1" "Old secret text."}}))
        public-plan (:value (synth/plan-synthesis [public-node]
                                                  (synth/empty-lock)
                                                  {:previous-inputs {"summary-1" "Old public text."}}))]
    (is (false? (:up_to_date? private-plan)))
    (is (true? (get-in private-plan [:items 0 :redacted])))
    (is (= "[redacted-excerpt]" (get-in private-plan [:items 0 :diff :diff])))
    (is (not (string/includes? (pr-str private-plan) "Old secret text.")))
    (is (not (string/includes? (pr-str private-plan) "Keep core logic pure.")))
    (is (string/includes? (get-in public-plan [:items 0 :diff :diff]) "-Old public text."))))

(deftest run-synthesis-reuses-fresh-nodes-and-stays-deterministic-test
  (let [calls (atom [])
        runner (fn [req]
                 (swap! calls conj (:node-id req))
                 (str "Output for " (:node-id req)))
        first-run (:value (synth/run-synthesis [sample-node] nil runner))
        second-run (:value (synth/run-synthesis [sample-node] (:lock first-run) runner))
        re-run-yaml (:value (synth/canonical-lock-yaml (:lock second-run)))
        first-yaml (:value (synth/canonical-lock-yaml (:lock first-run)))]
    (is (= ["summary-1"] @calls))
    (is (= ["summary-1"] (:updated_ids first-run)))
    (is (= [] (:reused_ids first-run)))
    (is (= [] (:updated_ids second-run)))
    (is (= ["summary-1"] (:reused_ids second-run)))
    (is (= first-yaml re-run-yaml))
    (is (= (hash/sha256-string "Output for summary-1")
           (get-in (:lock first-run) [:entries "summary-1" :output_hash])))))

(deftest partial-run-synthesis-preserves-untouched-entries-and-omits-empty-model-test
  (let [node-a (assoc sample-node :node_id "a-node")
        node-b (-> sample-node
                   (assoc :node_id "b-node")
                   (dissoc :model :source_ids :witness_ids))
        runner (fn [{:keys [node-id]}] (str "Locked " node-id))
        initial (:value (synth/run-synthesis [node-a] nil runner))
        partial-res (synth/run-synthesis [node-b] (:lock initial) runner)]
    (is (result/ok? partial-res) (pr-str partial-res))
    (let [merged-lock (get-in partial-res [:value :lock])]
      (is (= ["a-node" "b-node"] (vec (keys (:entries merged-lock)))))
      (is (not (contains? (get-in merged-lock [:entries "b-node"]) :model)))
      (is (true? (get-in (synth/verify-lock [node-a node-b] merged-lock) [:value :fresh]))))))