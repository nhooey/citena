(ns citena.epistemic-test
  "Unit and property tests for Citena's Lean-style kernel entry points and
  epistemic graph (`citena.epistemic.graph`, `citena.epistemic.query`,
  `citena.kernel.{anchor,drift,overlay}`), covering multi-hop transitive
  `ground-closure`, ordered `reasoning_breadcrumbs`, `cited | original |
  uncited` classification, typed `:citena/EpistemicEdge` cycle rejection, and
  strict `verification_status` grounding."
  (:require
   [citena.api :as api]
   [citena.defaults :as defaults]
   [citena.epistemic.graph :as epistemic-graph]
   [citena.epistemic.query :as epistemic-query]
   [citena.kernel.anchor :as kernel-anchor]
   [citena.kernel.drift :as kernel-drift]
   [citena.kernel.overlay :as kernel-overlay]
   [citena.result :as result]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]))

(def ^:private path-placeholder
  (:redacted_path_placeholder (defaults/section :privacy)))

(defn- multi-hop-graph
  []
  {:works {"wk-rfc" {:work_id "wk-rfc"
                     :title "HTTP Semantics"
                     :authors ["IETF"]
                     :year 2022}
           "wk-sec" {:work_id "wk-sec"
                     :title "Security Handbook"
                     :authors ["Sec Team"]
                     :year 2025}}
   :sources {"src-rfc" {:witness {:witness_id "w-rfc"
                                  :kind :web_doc
                                  :work_id "wk-rfc"
                                  :url "https://example.org/rfc9110"
                                  :version_url "https://archive.example.org/rfc9110"
                                  :version_date "2026-04-01"}}
             "src-priv" {:witness {:witness_id "w-priv"
                                   :kind :local_file
                                   :work_id "wk-sec"
                                   :path "/private/internal-runbook.md"
                                   :private true}}}
   :nodes {"source-principle-a"
           {:id "source-principle-a"
            :verification_status :verified
            :reasons [{:audience :maintainer :text "Grounded directly in RFC 9110."}
                      {:audience :agent :text "Treat GET as safe and idempotent."}]
            :citations [{:source_id "src-rfc" :mode :cite}]}

           "derived-principle-b"
           {:id "derived-principle-b"
            :verification_status :verified
            :reasons [{:audience :maintainer :text "Derived retry rule from safe GET semantics."}
                      {:audience :agent :text "Only auto-retry idempotent requests."}]
            :traces_to [{:to "source-principle-a"
                         :relation :derives_from
                         :warrant {:kind "editorial"
                                   :summary "Safe GET methods permit automatic retries."}}]}

           "claim-c"
           {:id "claim-c"
            :verification_status :verified
            :traces_to [{:to "derived-principle-b"
                         :relation :refines
                         :warrant {:kind "engineering-rule"
                                   :summary "Apply bounded backoff to GET retries."}}]}

           "claim-private-hop"
           {:id "claim-private-hop"
            :verification_status :partial
            :traces_to [{:to "src-priv"
                         :relation :supports
                         :warrant {:kind "ops"
                                   :summary "Runbook threshold from /private/internal-runbook.md."}}]}

           "pref-original"
           {:id "pref-original"
            :origin :original
            :verification_status :unsupported
            :reasons [{:audience :maintainer :text "Intentional house style preference."}]}

           "uncited-direct"
           {:id "uncited-direct"
            :verification_status :unverified}

           "uncited-via-original"
           {:id "uncited-via-original"
            :verification_status :unsupported
            :traces_to [{:to "pref-original"
                         :relation :refines
                         :warrant {:kind "style"
                                   :summary "Refines house style without external evidence."}}]}}})

(deftest multi-hop-ground-closure-and-breadcrumbs-test
  (let [g (multi-hop-graph)
        valid-res (epistemic-graph/validate-graph g)
        closure (epistemic-query/ground-closure g)
        c-entry (get-in closure [:nodes "claim-c"])
        b-entry (get-in closure [:nodes "derived-principle-b"])
        priv-entry (get-in closure [:nodes "claim-private-hop"])
        priv-raw (epistemic-query/node-ground-closure g "claim-private-hop" {:show-private true})
        orig-entry (get-in closure [:nodes "pref-original"])
        uncited-orig-entry (get-in closure [:nodes "uncited-via-original"])]
    (testing "multi-hop graph with transitively grounded :verified claim passes strict validation"
      (is (result/ok? valid-res) (pr-str valid-res)))

    (testing "Claim C -> Derived Principle B -> Ground Source A flattens terminal witnesses and preserves ordered breadcrumbs"
      (is (= :cited (:origin c-entry)))
      (is (= ["w-rfc"] (:ground_witness_ids c-entry)))
      (is (= ["src-rfc"] (:ground_source_ids c-entry)))
      (is (= ["wk-rfc"] (:ground_work_ids c-entry)))
      (is (= ["derived-principle-b" "source-principle-a"] (:via_nodes c-entry)))
      (is (= 1 (count (:ground_witnesses c-entry))))
      (is (= "w-rfc" (get-in c-entry [:ground_witnesses 0 :witness_id])))
      (is (= ["src-rfc"] (get-in c-entry [:ground_witnesses 0 :source_ids])))
      (is (= "wk-rfc" (get-in c-entry [:ground_works 0 :work_id])))
      (is (= [{:from "claim-c"
               :to "derived-principle-b"
               :depth 1
               :target_kind :node
               :relation :refines
               :warrant {:kind "engineering-rule"
                         :summary "Apply bounded backoff to GET retries."}
               :reasons [{:audience :maintainer :text "Derived retry rule from safe GET semantics."}
                         {:audience :agent :text "Only auto-retry idempotent requests."}]
               :maintainer_reasons [{:audience :maintainer :text "Derived retry rule from safe GET semantics."}]
               :agent_reasons [{:audience :agent :text "Only auto-retry idempotent requests."}]}
              {:from "derived-principle-b"
               :to "source-principle-a"
               :depth 2
               :target_kind :node
               :relation :derives_from
               :warrant {:kind "editorial"
                         :summary "Safe GET methods permit automatic retries."}
               :reasons [{:audience :maintainer :text "Grounded directly in RFC 9110."}
                         {:audience :agent :text "Treat GET as safe and idempotent."}]
               :maintainer_reasons [{:audience :maintainer :text "Grounded directly in RFC 9110."}]
               :agent_reasons [{:audience :agent :text "Treat GET as safe and idempotent."}]}]
             (:reasoning_breadcrumbs c-entry)))
      (is (= (:reasoning_breadcrumbs c-entry)
             (epistemic-query/reasoning-breadcrumbs g "claim-c")))
      (is (= ["w-rfc"] (:ground_witness_ids b-entry))))

    (testing "origin: original classifies as :original without requiring external witnesses, while zero-ground nodes classify as :uncited"
      (is (= :original (:origin orig-entry)))
      (is (= [] (:ground_witness_ids orig-entry)))
      (is (= :uncited (:origin uncited-orig-entry)))
      (is (= [] (:ground_witness_ids uncited-orig-entry)))
      (is (= ["pref-original"] (:via_nodes uncited-orig-entry)))
      (is (= {:cited ["claim-c" "claim-private-hop" "derived-principle-b" "source-principle-a"]
              :original ["pref-original"]
              :uncited ["uncited-direct" "uncited-via-original"]
              :counts {:cited 4 :original 1 :uncited 2}}
             (:frontier closure)))
      (is (= (:frontier closure) (epistemic-graph/first-party-frontier g))))

    (testing "redacts private ground witnesses unless :show-private true"
      (is (= path-placeholder (get-in priv-entry [:ground_witnesses 0 :witness :path])))
      (is (true? (get-in priv-entry [:ground_witnesses 0 :witness :redacted])))
      (is (= "/private/internal-runbook.md"
             (get-in priv-raw [:ground_witnesses 0 :witness :path]))))))

(deftest diamond-dag-ground-closure-deduplication-test
  (let [g {:sources {"src-1" {:witness {:witness_id "w-1" :kind :web_doc :url "https://example.org/1"}}
                     "src-2" {:witness {:witness_id "w-2" :kind :web_doc :url "https://example.org/2"}}}
           :nodes {"base" {:id "base"
                           :citations [{:source_id "src-1" :mode :cite}]}
                   "left" {:id "left"
                           :traces_to [{:to "base" :relation :derives_from}]}
                   "right" {:id "right"
                            :citations [{:source_id "src-2" :mode :cite}]
                            :traces_to [{:to "base" :relation :supports}]}
                   "top" {:id "top"
                          :traces_to [{:to "left" :relation :refines}
                                      {:to "right" :relation :refines}]}}}
        entry (epistemic-query/node-ground-closure g "top")]
    (is (= :cited (:origin entry)))
    (is (= ["w-1" "w-2"] (:ground_witness_ids entry)))
    (is (= ["src-1" "src-2"] (:ground_source_ids entry)))
    (is (= ["base" "left" "right"] (:via_nodes entry)))
    (is (= [["top" "left" 1]
            ["top" "right" 1]
            ["left" "base" 2]
            ["right" "base" 2]]
           (mapv (juxt :from :to :depth) (:reasoning_breadcrumbs entry))))))

(deftest strict-verify-rejects-uncited-verified-and-partial-claims-test
  (testing "node lacking origin: original with zero transitive ground witnesses fails strict validation and verify when verified or partial"
    (doseq [status [:verified :partial]]
      (let [proj {:document {:schema_version 1
                             :id "uncited-strict-doc"
                             :nodes [{:id "orig-base"
                                      :kind :prose
                                      :origin :original
                                      :verification_status :unsupported
                                      :body "House preference."}
                                     {:id "ungrounded-claim"
                                      :kind :prose
                                      :verification_status status
                                      :traces_to [{:to "orig-base" :relation :derives_from}]
                                      :body "Claims verified without external ground witnesses."}]}}
            strict-res (api/verify proj {:strict? true :skip-drift? true})
            non-strict-res (api/verify proj {:strict? false :skip-drift? true})]
        (is (result/err? strict-res) (pr-str status))
        (is (= :graph/missing-citations (-> strict-res :errors first :code)))
        (is (result/ok? non-strict-res) (pr-str non-strict-res)))))

  (testing "node claiming verified via multi-hop traces_to chain to ground source passes api/verify --strict and api/provenance :ground-closure"
    (let [proj {:sources {:schema_version 1
                          :works {"wk-1" {:work_id "wk-1" :title "Reference"}}
                          :sources {"src-1" {:witness {:witness_id "w-1"
                                                       :kind :web_doc
                                                       :work_id "wk-1"
                                                       :url "https://example.org/ref"}}
                                    "src-priv" {:witness {:witness_id "w-priv"
                                                          :kind :local_file
                                                          :path "/secret/private-doc.md"}}}}
                :document {:schema_version 1
                           :id "grounded-doc"
                           :nodes [{:id "principle-a"
                                    :kind :prose
                                    :verification_status :verified
                                    :reasons [{:audience :maintainer :text "Grounded in /secret/private-doc.md."}]
                                    :citations [{:source_id "src-1" :mode :cite}
                                                {:source_id "src-priv" :mode :cite}]
                                    :body "Base principle."}
                                   {:id "claim-b"
                                    :kind :prose
                                    :verification_status :verified
                                    :traces_to [{:to "principle-a"
                                                 :relation :derives_from
                                                 :warrant {:kind "editorial"
                                                           :summary "Derived from principle-a."}}]
                                    :body "Derived claim."}]}}
          verify-res (api/verify proj {:strict? true :skip-drift? true})
          gc-all (api/provenance proj {:query :ground-closure})
          gc-node (api/provenance proj {:query :ground-closure :target "claim-b"})
          gc-missing (api/provenance proj {:query :ground-closure :target "does-not-exist"})]
      (is (result/ok? verify-res) (pr-str verify-res))
      (is (true? (get-in verify-res [:value :passed])))
      (is (result/ok? gc-all) (pr-str gc-all))
      (is (result/ok? gc-node) (pr-str gc-node))
      (is (= ["w-1" "w-priv"] (get-in gc-node [:value :ground_witness_ids])))
      (is (= ["wk-1"] (get-in gc-node [:value :ground_work_ids])))
      (is (= :cited (get-in gc-node [:value :origin])))
      (is (not (string/includes? (pr-str (:value gc-node)) "/secret/private-doc.md")))
      (is (result/err? gc-missing))
      (is (= :api/unknown-target (-> gc-missing :errors first :code))))))

(deftest kernel-entry-points-parity-test
  (let [doc "# Intro\n\nKernel anchor text.\n"
        container {:kind :heading_section :heading_path ["intro"]}
        span {:exact "Kernel anchor text." :match_mode :raw_markdown}
        resolved (kernel-anchor/resolve-anchor doc {:container container :span span})]
    (is (result/ok? resolved) (pr-str resolved))
    (let [hashes (get-in resolved [:value :hashes])
          sources {"s1" {:path "intro.md"
                         :container container
                         :span span
                         :hashes hashes
                         :witness {:witness_id "w1"
                                   :kind :vcs_file
                                   :repo "https://example.org/r.git"
                                   :rev "0123456789abcdef"
                                   :path "intro.md"}}}
          overlay-res (kernel-overlay/merge-source-overlay sources {:source_id "s1" :mode :cite})
          drift-res (kernel-drift/evaluate-drift [{:source_id "s1" :mode :cite}]
                                                 {:sources sources
                                                  :source-store {"s1" {"intro.md" doc}}})]
      (is (result/ok? overlay-res))
      (is (= :fresh (get-in drift-res [:results 0 :status]))))))

(def ^:private gen-relation
  (gen/elements [:derives_from :supports :refines :contradicts :supersedes :axiomatizes]))

(defspec multi-hop-typed-chains-flatten-ground-witnesses-and-classify-cited 40
  (prop/for-all [len (gen/choose 2 7)
                 rel gen-relation]
                (let [ids (mapv #(str "node-" %) (range len))
                      sources {"src-ground" {:witness {:witness_id "w-ground"
                                                       :kind :web_doc
                                                       :work_id "wk-ground"
                                                       :url "https://example.org/ground"}}}
                      works {"wk-ground" {:work_id "wk-ground" :title "Ground Work"}}
                      nodes (into {}
                                  (map-indexed
                                   (fn [i nid]
                                     [nid (if (zero? i)
                                            {:id nid
                                             :verification_status :verified
                                             :reasons [{:audience :maintainer :text (str "Ground reason " nid)}]
                                             :citations [{:source_id "src-ground" :mode :cite}]}
                                            {:id nid
                                             :verification_status :verified
                                             :reasons [{:audience :maintainer :text (str "Step reason " nid)}]
                                             :traces_to [{:to (nth ids (dec i))
                                                          :relation rel
                                                          :warrant {:kind "editorial"
                                                                    :summary (str "Hop to " (nth ids (dec i)))}}]})])
                                   ids))
                      g {:works works :sources sources :nodes nodes}
                      val-res (epistemic-graph/validate-graph g {:strict? true})
                      gc (epistemic-query/ground-closure g)
                      leaf-id (peek ids)
                      leaf-closure (get-in gc [:nodes leaf-id])]
                  (and (result/ok? val-res)
                       (= (vec (sort ids)) (get-in gc [:frontier :cited]))
                       (empty? (get-in gc [:frontier :original]))
                       (empty? (get-in gc [:frontier :uncited]))
                       (= ["w-ground"] (:ground_witness_ids leaf-closure))
                       (= ["src-ground"] (:ground_source_ids leaf-closure))
                       (= ["wk-ground"] (:ground_work_ids leaf-closure))
                       (= (dec len) (count (:reasoning_breadcrumbs leaf-closure)))
                       (= (vec (range 1 len))
                          (mapv :depth (:reasoning_breadcrumbs leaf-closure)))))))

(defspec original-rooted-chains-partition-original-and-uncited 40
  (prop/for-all [len (gen/choose 2 6)
                 rel gen-relation]
                (let [ids (mapv #(str "orig-" %) (range len))
                      nodes (into {}
                                  (map-indexed
                                   (fn [i nid]
                                     [nid (if (zero? i)
                                            {:id nid
                                             :origin :original
                                             :verification_status :unsupported}
                                            {:id nid
                                             :verification_status :unsupported
                                             :traces_to [{:to (nth ids (dec i))
                                                          :relation rel}]})])
                                   ids))
                      g {:nodes nodes}
                      val-res (epistemic-graph/validate-graph g {:strict? true})
                      gc (epistemic-query/ground-closure g)]
                  (and (result/ok? val-res)
                       (empty? (get-in gc [:frontier :cited]))
                       (= [(first ids)] (get-in gc [:frontier :original]))
                       (= (vec (sort (rest ids))) (get-in gc [:frontier :uncited]))))))

(defspec typed-epistemic-edge-cycles-are-always-rejected 40
  (prop/for-all [len (gen/choose 1 6)
                 rel gen-relation]
                (let [ids (mapv #(str "cyc-" %) (range len))
                      nodes (into {}
                                  (map-indexed
                                   (fn [i nid]
                                     [nid {:id nid
                                           :traces_to [{:to (nth ids (mod (inc i) len))
                                                        :relation rel
                                                        :warrant {:kind "formal"
                                                                  :summary "Synthetic cycle edge"}}]}])
                                   ids))
                      res (epistemic-graph/validate-graph {:nodes nodes})
                      cycle-err (some #(when (= :graph/cycle (:code %)) %) (:errors res))
                      cpath (:cycle cycle-err)]
                  (and (result/err? res)
                       (some? cycle-err)
                       (= (first cpath) (last cpath))
                       (= (inc len) (count cpath))))))
