(ns citena.graph-test
  (:require
   [citena.defaults :as defaults]
   [citena.emit.provenance :as emit-prov]
   [citena.graph :as graph]
   [citena.result :as result]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]))

(def ^:private sha-a (str "sha256:" (apply str (repeat 64 "a"))))
(def ^:private sha-b (str "sha256:" (apply str (repeat 64 "b"))))
(def ^:private sha-c (str "sha256:" (apply str (repeat 64 "c"))))
(def ^:private sha-d (str "sha256:" (apply str (repeat 64 "d"))))
(def ^:private sha-e (str "sha256:" (apply str (repeat 64 "e"))))

(def ^:private path-placeholder
  (:redacted_path_placeholder (defaults/section :privacy)))

(def ^:private excerpt-placeholder
  (:redacted_excerpt_placeholder (defaults/section :privacy)))

(defn- sample-graph
  []
  {:works {"wk-spec" {:work_id "wk-spec"
                      :title "Reference Specification"
                      :authors ["Example Author"]
                      :year 2026}
           "wk-alt" {:work_id "wk-alt"
                     :title "Alternative Handbook"
                     :authors ["Other Author"]
                     :year 2024}}
   :sources {"src-git" {:witness {:witness_id "w-git"
                                  :kind :git_file
                                  :work_id "wk-spec"
                                  :repo "https://example.org/org/repo.git"
                                  :rev "0123456789abcdef"
                                  :path "docs/guide.md"}
                        :container {:kind :heading_section
                                    :heading_path ["Overview" "Goals"]}
                        :hashes {:file_sha256 sha-a
                                 :container_exact_sha256 sha-b
                                 :container_norm_sha256 sha-c
                                 :quote_sha256 sha-d}}
             "src-local" {:witness {:witness_id "w-local"
                                    :kind :local_file
                                    :path "/private/notes/internal.md"
                                    :private true}
                          :span {:exact "secret local quote"
                                 :prefix "before "
                                 :suffix " after"
                                 :match_mode :raw_markdown}
                          :hashes {:file_sha256 sha-a
                                   :quote_sha256 sha-d}}
             "src-book" {:witness {:witness_id "w-book"
                                   :kind :bibliographic
                                   :work_id "wk-spec"
                                   :copyrighted true
                                   :title "Reference Book"
                                   :year 2025}
                         :path "refs/book.md"
                         :span {:exact "protected copyrighted passage"
                                :match_mode :rendered_text}
                         :hashes {:file_sha256 sha-a
                                  :quote_sha256 sha-d}}
             "src-cli" {:witness {:witness_id "w-cli"
                                  :kind :local_cli
                                  :command ["tool" "--version"]
                                  :observed_at "2026-04-01T12:00:00Z"}}
             "src-alt" {:witness {:witness_id "w-alt"
                                  :kind :web_doc
                                  :work_id "wk-alt"
                                  :url "https://example.org/alt"}}}
   :nodes {"node-root" {:id "node-root"
                        :claim "Primary claim grounded in specification."
                        :disposition :included
                        :origin :derived
                        :verification_status :verified
                        :citations [{:source_id "src-git"
                                     :mode :transclude
                                     :span {:exact "public quote"
                                            :match_mode :raw_markdown}
                                     :hashes {:file_sha256 sha-a
                                              :quote_sha256 sha-e}}
                                    {:source_id "src-local"
                                     :mode :cite}]
                        :rejected_alternatives [{:option "Use alt handbook"
                                                 :reasons [{:audience :maintainer
                                                            :text "Superseded by reference spec."}]
                                                 :witness_ids ["w-alt"]}]}
           "node-child" {:id "node-child"
                         :claim "Derived downstream claim."
                         :disposition :included
                         :verification_status :partial
                         :traces_to ["node-root"]
                         :citations [{:source_id "src-book"
                                      :mode :cite}]}
           "node-grandchild" {:id "node-grandchild"
                              :claim "Leaf rule inheriting upstream change."
                              :disposition :omitted
                              :verification_status :unsupported
                              :traces_to ["node-child"]}
           "node-original" {:id "node-original"
                            :claim "First-party authoring decision."
                            :origin :original
                            :disposition :included
                            :verification_status :unsupported}
           "node-untraced" {:id "node-untraced"
                            :claim "Draft note pending citation."
                            :disposition :included
                            :verification_status :unverified}
           "node-rejected" {:id "node-rejected"
                            :claim "Rejected alternative claim."
                            :disposition :rejected
                            :verification_status :partial
                            :citations [{:source_id "src-git"
                                         :mode :diverge}
                                        {:source_id "src-alt"
                                         :mode :cite}]}}
   :synthesis_locks {"lock-main" {:node_ids ["node-grandchild"]
                                  :outputs ["output.md"]}
                     "lock-unrelated" {:node_ids ["node-original"]
                                       :outputs ["OTHER.md"]}}})

(deftest validate-graph-valid-and-standalone-witness-test
  (let [res (graph/validate-graph (sample-graph))]
    (is (result/ok? res))
    (is (= sha-e (get-in (:value res) [:resolved_citations "node-root" 0 :hashes :quote_sha256])))
    (is (= sha-b (get-in (:value res) [:resolved_citations "node-root" 0 :hashes :container_exact_sha256])))
    (is (= {:kind :heading_section :heading_path ["Overview" "Goals"]}
           (get-in (:value res) [:resolved_citations "node-root" 0 :anchor :container])))
    (is (nil? (get-in (:value res) [:resolved_citations "node-root" 1 :work_id]))))

  (testing "accepts standalone witnesses with no Work wrapper at all and defaults omitted witness_id to source_id"
    (let [standalone {:sources {"s1" {:witness {:kind :local_cli
                                                :command ["echo" "ok"]}}}
                      :nodes {"n1" {:verification_status :verified
                                    :citations [{:source_id "s1" :mode :cite}]}}}
          res (graph/validate-graph standalone)]
      (is (result/ok? res) (pr-str res))
      (is (= "s1" (get-in (:value res) [:resolved_citations "n1" 0 :witness :witness_id]))))))

(deftest validate-graph-dangling-and-cycle-errors-test
  (testing "rejects dangling work_id, source_id, witness_id, and traces_to"
    (let [bad (-> (sample-graph)
                  (assoc-in [:sources "src-cli" :witness :work_id] "wk-missing")
                  (assoc-in [:nodes "node-original" :citations]
                            [{:source_id "src-missing" :mode :cite}])
                  (assoc-in [:nodes "node-original" :witness_ids] ["w-missing"])
                  (assoc-in [:nodes "node-original" :traces_to] ["node-missing"]))
          res (graph/validate-graph bad)
          codes (set (map :code (:errors res)))]
      (is (result/err? res))
      (is (contains? codes :graph/dangling-work-id))
      (is (contains? codes :graph/dangling-source-id))
      (is (contains? codes :graph/dangling-witness-id))
      (is (contains? codes :graph/dangling-trace-id))))

  (testing "detects self-loop and multi-node DAG cycles with exact cycle paths"
    (let [self-loop {:nodes {"a" {:traces_to ["a"]}}}
          self-res (graph/validate-graph self-loop)
          cycle-3 {:nodes {"entry" {:traces_to ["b"]}
                           "a" {:traces_to ["b"]}
                           "b" {:traces_to ["c"]}
                           "c" {:traces_to ["a"]}}}
          cycle-res (graph/validate-graph cycle-3)]
      (is (result/err? self-res))
      (is (= :graph/cycle (-> self-res :errors first :code)))
      (is (= ["a" "a"] (-> self-res :errors first :cycle)))
      (is (result/err? cycle-res))
      (is (= :graph/cycle (-> cycle-res :errors first :code)))
      (is (= ["a" "b" "c" "a"] (-> cycle-res :errors first :cycle))))))

(deftest overlay-anchor-invariant-test
  (testing "rejects post-overlay missing container hashes when inheriting container from sources.yaml"
    (let [g {:sources {"s-container" {:witness {:witness_id "w-1"
                                                :kind :git_file
                                                :repo "https://example.org/r.git"
                                                :rev "0123456789abcdef"
                                                :path "a.md"}
                                      :container {:kind :heading_section
                                                  :heading_path ["Intro"]}}}
             :nodes {"n1" {:citations [{:source_id "s-container"
                                        :mode :cite
                                        :span {:exact "hello" :match_mode :raw_markdown}
                                        :hashes {:file_sha256 sha-a
                                                 :quote_sha256 sha-d}}]}}}
          res (graph/validate-graph g)]
      (is (result/err? res))
      (is (= :schema/missing-container-hashes (-> res :errors first :code)))))

  (testing "rejects post-overlay unexpected container hashes on whole-file source"
    (let [g {:sources {"s-file" {:witness {:witness_id "w-1"
                                           :kind :git_file
                                           :repo "https://example.org/r.git"
                                           :rev "0123456789abcdef"
                                           :path "a.txt"}}}
             :nodes {"n1" {:citations [{:source_id "s-file"
                                        :mode :cite
                                        :span {:exact "hello" :match_mode :raw_markdown}
                                        :hashes {:file_sha256 sha-a
                                                 :container_exact_sha256 sha-b
                                                 :container_norm_sha256 sha-c
                                                 :quote_sha256 sha-d}}]}}}
          res (graph/validate-graph g)]
      (is (result/err? res))
      (is (= :schema/unexpected-container-hashes (-> res :errors first :code)))))

  (testing "rejects post-overlay missing container hashes when hashes omit span"
    (let [g {:sources {"s-container" {:witness {:witness_id "w-1"
                                                :kind :local_file
                                                :path "a.md"}
                                      :container {:kind :heading_section
                                                  :heading_path ["Intro"]}}}
             :nodes {"n1" {:citations [{:source_id "s-container"
                                        :mode :cite
                                        :hashes {:file_sha256 sha-a
                                                 :quote_sha256 sha-d}}]}}}
          res (graph/validate-graph g)]
      (is (result/err? res))
      (is (= :schema/missing-container-hashes (-> res :errors first :code)))))

  (testing "drops invalidated inherited hashes when overriding container, span, or path"
    (let [base-src {"s-full" {:witness {:witness_id "w-1"
                                        :kind :git_file
                                        :repo "https://example.org/r.git"
                                        :rev "0123456789abcdef"
                                        :path "a.md"}
                              :container {:kind :heading_section
                                          :heading_path ["Section A"]}
                              :span {:exact "old quote"
                                     :match_mode :raw_markdown}
                              :hashes {:file_sha256 sha-a
                                       :container_exact_sha256 sha-b
                                       :container_norm_sha256 sha-c
                                       :quote_sha256 sha-d}}}
          override-container (graph/validate-graph
                              {:sources base-src
                               :nodes {"n1" {:citations [{:source_id "s-full"
                                                          :mode :cite
                                                          :container {:kind :heading_section
                                                                      :heading_path ["Section B"]}
                                                          :span {:exact "new quote"
                                                                 :match_mode :raw_markdown}}]}}})
          override-span (graph/validate-graph
                         {:sources base-src
                          :nodes {"n1" {:citations [{:source_id "s-full"
                                                     :mode :cite
                                                     :span {:exact "new quote"
                                                            :match_mode :raw_markdown}}]}}})
          override-path (graph/validate-graph
                         {:sources base-src
                          :nodes {"n1" {:citations [{:source_id "s-full"
                                                     :mode :cite
                                                     :path "b.md"}]}}})]
      (is (result/err? override-container))
      (is (result/err? override-span))
      (is (result/ok? override-path))
      (is (nil? (get-in (:value override-path) [:resolved_citations "n1" 0 :hashes])))
      (is (nil? (get-in (:value override-path) [:resolved_citations "n1" 0 :anchor :hashes]))))))

(deftest verification-status-four-state-test
  (let [base-source {"s1" {:witness {:witness_id "w1"
                                     :kind :local_cli
                                     :command ["true"]}}}]
    (testing "verified and partial require citations when strict? is true"
      (doseq [st [:verified :partial]]
        (let [g {:sources base-source
                 :nodes {"n1" {:verification_status st}}}
              strict-res (graph/validate-graph g)
              loose-res (graph/validate-graph g {:strict? false})]
          (is (result/err? strict-res) (pr-str st))
          (is (= :graph/missing-citations (-> strict-res :errors first :code)))
          (is (result/ok? loose-res) (pr-str st)))))

    (testing "unverified always forbids fabricated citations"
      (let [g {:sources base-source
               :nodes {"n1" {:verification_status :unverified
                             :citations [{:source_id "s1" :mode :cite}]}}}]
        (is (= :graph/unexpected-citations
               (-> (graph/validate-graph g) :errors first :code)))
        (is (= :graph/unexpected-citations
               (-> (graph/validate-graph g {:strict? false}) :errors first :code)))))

    (testing "unsupported permits zero or more citations"
      (is (result/ok? (graph/validate-graph {:sources base-source
                                             :nodes {"n1" {:verification_status :unsupported}}})))
      (is (result/ok? (graph/validate-graph {:sources base-source
                                             :nodes {"n1" {:verification_status :unsupported
                                                           :citations [{:source_id "s1" :mode :cite}]}}}))))))

(deftest duplicate-witness-conflict-test
  (let [g {:sources {"s1" {:witness {:witness_id "w1" :kind :local_file :path "a.md"}}
                     "s2" {:witness {:witness_id "w1" :kind :local_file :path "b.md"}}}}
        res (graph/validate-graph g)]
    (is (result/err? res))
    (is (= :graph/duplicate-witness-id (-> res :errors first :code)))))

(deftest validate-graph-locks-shape-test
  (let [res (graph/validate-graph {:synthesis_locks ["not-a-map"]})
        codes (set (map :code (:errors res)))]
    (is (result/err? res))
    (is (contains? codes :graph/invalid-synthesis-locks))))

(deftest author-clusters-query-test
  (let [clusters (graph/author-clusters (sample-graph))
        work-ids (mapv :work_id (:works clusters))
        top-work (first (:works clusters))
        local-src (some #(when (= "src-local" (:source_id %)) %) (:sources clusters))]
    (is (= ["wk-spec" "wk-alt"] work-ids))
    (is (= 3 (:count top-work)))
    (is (= ["node-child" "node-root"] (:included_ids top-work)))
    (is (= ["node-rejected"] (:rejected_ids top-work)))
    (is (= 1 (:rejected_alternative_count (second (:works clusters)))))
    (is (= path-placeholder (get-in local-src [:witness :path])))
    (is (true? (get-in local-src [:witness :redacted])))
    (is (= (graph/author-clusters (sample-graph)) clusters)))

  (testing "includes node-level witness_ids without double-counting cited witnesses"
    (let [g {:works {"wk-1" {:work_id "wk-1" :title "Spec"}}
             :sources {"src-1" {:witness {:witness_id "w-1"
                                          :kind :local_file
                                          :work_id "wk-1"
                                          :path "/private/spec.md"}}}
             :nodes {"n-wid-only" {:disposition :included
                                   :witness_ids ["w-1"]}
                     "n-both" {:disposition :included
                               :witness_ids ["w-1"]
                               :citations [{:source_id "src-1" :mode :cite}]}}}
          clusters (graph/author-clusters g)
          wk (first (:works clusters))
          src (first (:sources clusters))]
      (is (= 2 (:count wk)))
      (is (= ["n-both" "n-wid-only"] (:included_ids wk)))
      (is (= 2 (:count src)))
      (is (= ["n-both" "n-wid-only"] (:included_ids src))))))

(deftest first-party-frontier-query-test
  (let [frontier (graph/first-party-frontier (sample-graph))]
    (is (= ["node-original"] (:original frontier)))
    (is (= ["node-child" "node-grandchild" "node-rejected" "node-root"] (:derived frontier)))
    (is (= ["node-untraced"] (:untraced frontier)))
    (is (= {:original 1 :derived 4 :untraced 1} (:counts frontier)))))

(deftest blast-radius-query-test
  (let [by-work (graph/blast-radius (sample-graph) "wk-spec")
        by-path (graph/blast-radius (sample-graph) "/private/notes/internal.md")
        by-path-priv (graph/blast-radius (sample-graph) "/private/notes/internal.md" {:show-private true})
        by-alt-witness (graph/blast-radius (sample-graph) "w-alt")]
    (testing "traces reverse transitive impact from work to nodes, dispositions, and locks"
      (is (= :work (:target_kind by-work)))
      (is (= ["node-child" "node-grandchild" "node-rejected" "node-root"] (:nodes by-work)))
      (is (= ["lock-main"] (:synthesis_locks by-work)))
      (is (= [{:node_id "node-child" :disposition :included}
              {:node_id "node-grandchild" :disposition :omitted}
              {:node_id "node-rejected" :disposition :rejected}
              {:node_id "node-root" :disposition :included}]
             (:dispositions by-work))))

    (testing "redacts private local_file path target unless :show-private true"
      (is (= path-placeholder (:target by-path)))
      (is (= :path (:target_kind by-path)))
      (is (= ["node-child" "node-grandchild" "node-root"] (:nodes by-path)))
      (is (= "/private/notes/internal.md" (:target by-path-priv))))

    (testing "includes rejected_alternatives referencing changed witness"
      (is (= [{:node_id "node-root" :index 0 :option "Use alt handbook"}]
             (:rejected_alternatives by-alt-witness))))

    (testing "propagates private claim-level and source-entry path overrides and source_id to witnesses"
      (let [shared-w {:witness_id "w-priv"
                      :kind :local_file
                      :path "/private/base.md"
                      :private true}
            override-g {:sources {"s-priv" {:witness shared-w
                                            :path "/private/src-override.md"}
                                  "s-sib" {:witness shared-w}}
                        :nodes {"n1" {:citations [{:source_id "s-priv"
                                                   :mode :cite
                                                   :path "/private/claim-override.md"}]
                                      :rejected_alternatives [{:option "Old"
                                                               :reasons [{:audience :maintainer :text "no"}]
                                                               :witness_ids ["w-priv"]}]}
                                "n2" {:citations [{:source_id "s-sib" :mode :cite}]}}
                        :synthesis_locks {"lock-path" {:paths ["/private/claim-override.md"]}
                                          "lock-nil" {:paths [nil]}}}
            by-claim-path (graph/blast-radius override-g "/private/claim-override.md")
            by-claim-priv (graph/blast-radius override-g "/private/claim-override.md" {:show-private true})
            by-src-path (graph/blast-radius override-g "/private/src-override.md")
            by-src-id (graph/blast-radius override-g "s-priv")
            by-nil (graph/blast-radius override-g nil)]
        (is (= path-placeholder (:target by-claim-path)))
        (is (= :path (:target_kind by-claim-path)))
        (is (= ["s-priv" "s-sib"] (:sources by-claim-path)))
        (is (= ["w-priv"] (:witnesses by-claim-path)))
        (is (= ["n1" "n2"] (:nodes by-claim-path)))
        (is (= [{:node_id "n1" :index 0 :option "Old"}] (:rejected_alternatives by-claim-path)))
        (is (= ["lock-path"] (:synthesis_locks by-claim-path)))
        (is (= "/private/claim-override.md" (:target by-claim-priv)))
        (is (= path-placeholder (:target by-src-path)))
        (is (= ["w-priv"] (:witnesses by-src-path)))
        (is (= [{:node_id "n1" :index 0 :option "Old"}] (:rejected_alternatives by-src-path)))
        (is (= ["w-priv"] (:witnesses by-src-id)))
        (is (= ["s-priv" "s-sib"] (:sources by-src-id)))
        (is (= :unknown (:target_kind by-nil)))
        (is (= [] (:synthesis_locks by-nil)))))))

(deftest claim-source-pairs-redaction-and-determinism-test
  (let [redacted (graph/claim-source-pairs (sample-graph))
        revealed (graph/claim-source-pairs (sample-graph) {:show-private true})
        find-pair (fn [res nid sid]
                    (some #(when (and (= nid (:node_id %))
                                      (= sid (:source_id %)))
                             %)
                          (:pairs res)))
        local-pair (find-pair redacted "node-root" "src-local")
        local-pair-priv (find-pair revealed "node-root" "src-local")
        book-pair (find-pair redacted "node-child" "src-book")
        git-pair (find-pair redacted "node-root" "src-git")]
    (is (= redacted (graph/claim-source-pairs (sample-graph))))
    (is (= path-placeholder (:path local-pair)))
    (is (= path-placeholder (get-in local-pair [:witness :path])))
    (is (= excerpt-placeholder (get-in local-pair [:span :exact])))
    (is (= excerpt-placeholder (get-in local-pair [:span :prefix])))
    (is (= excerpt-placeholder (get-in local-pair [:span :suffix])))
    (is (true? (:redacted local-pair)))
    (is (= "/private/notes/internal.md" (:path local-pair-priv)))
    (is (= "secret local quote" (get-in local-pair-priv [:span :exact])))
    (is (= "refs/book.md" (:path book-pair)))
    (is (= excerpt-placeholder (get-in book-pair [:span :exact])))
    (is (= "public quote" (get-in git-pair [:span :exact])))
    (is (not (:redacted git-pair)))))

(deftest unused-witnesses-and-public-only-policy-test
  (let [g {:sources {"used-cite" {:witness {:witness_id "w-cite"
                                            :kind :web_doc
                                            :url "https://example.org/cite"}}
                     "used-trace" {:witness {:witness_id "w-trace"
                                             :kind :local_cli
                                             :command ["true"]}}
                     "used-wid" {:witness {:witness_id "w-wid"
                                           :kind :bibliographic
                                           :title "Book"}}
                     "used-alt" {:witness {:witness_id "w-alt"
                                           :kind :web_doc
                                           :url "https://example.org/alt"}}
                     "used-ledger" {:witness {:witness_id "w-ledger"
                                              :kind :local_cli
                                              :command ["rustc" "--version"]}}
                     "used-excerpt" {:witness {:witness_id "w-excerpt"
                                               :kind :web_doc
                                               :url "https://example.org/excerpt"}}
                     "used-bib" {:witness {:witness_id "w-bib"
                                           :kind :bibliographic
                                           :title "Bib Ref"}}
                     "used-doc-cit" {:witness {:witness_id "w-doc-cit"
                                               :kind :web_doc
                                               :url "https://example.org/doc-cit"}}
                     "unused-pub" {:witness {:witness_id "w-unused-pub"
                                             :kind :web_doc
                                             :visibility :public
                                             :url "https://example.org/orphan"}}
                     "unused-priv" {:witness {:witness_id "w-unused-priv"
                                              :kind :local_file
                                              :path "/secret/orphan.md"}}}
           :nodes {"n1" {:verification_status :verified
                         :citations [{:source_id "used-cite" :mode :cite}]
                         :traces_to ["used-trace"]
                         :witness_ids ["w-wid"]
                         :rejected_alternatives [{:option "Old"
                                                  :reasons [{:audience :maintainer :text "no"}]
                                                  :witness_ids ["w-alt"]}]}
                   "n-excerpt" {:source_id "used-excerpt"}
                   "n-bib" {:witness_id "w-bib"}}}
        ledgers [{:schema_version 1
                  :entries [{:observed_at "2026-01-01"
                             :outcome :confirmed
                             :artifact_hashes {"a" sha-a}
                             :witness_ids ["w-ledger"]}]}]
        extra-cits [{:source_id "used-doc-cit" :mode :cite}]]
    (testing "detects only unreferenced sources across citations, nodes, ledgers, and doc-level citations"
      (let [unused (graph/unused-witnesses g {:ledgers ledgers :extra-citations extra-cits})
            unused-raw (graph/unused-witnesses g {:ledgers ledgers :extra-citations extra-cits :show-private true})]
        (is (= ["unused-priv" "unused-pub"] (mapv :source_id unused)))
        (is (= path-placeholder (get-in (first unused) [:witness :path])))
        (is (= "/secret/orphan.md" (get-in (first unused-raw) [:witness :path])))))

    (testing "check-public-only rejects local_file, private, copyrighted, and non-public visibility (including non-keyword)"
      (let [bad-g {:sources {"pub" {:witness {:witness_id "w-pub" :kind :web_doc :url "https://example.org/ok"}}
                             "loc" {:witness {:witness_id "w-loc" :kind :local_file :path "/secret/a.md"}}
                             "prv" {:witness {:witness_id "w-prv" :kind :web_doc :url "https://example.org/p" :private true}}
                             "vis" {:witness {:witness_id "w-vis" :kind :web_doc :url "https://example.org/v" :visibility :private}}
                             "vis-int" {:witness {:witness_id "w-vis-int" :kind :web_doc :url "https://example.org/vi" :visibility 42}}
                             "cpy" {:witness {:witness_id "w-cpy" :kind :bibliographic :title "Book" :visibility :copyrighted}}}}
            bad-res (graph/check-public-only bad-g)
            ok-res (graph/check-public-only {:sources {"pub" (get-in bad-g [:sources "pub"])
                                                       "explicit" {:witness {:witness_id "w-exp"
                                                                             :kind :web_doc
                                                                             :visibility :public
                                                                             :url "https://example.org/exp"}}}})]
        (is (result/err? bad-res))
        (is (= 5 (count (:errors bad-res))))
        (is (every? #(= :policy/non-public-witness (:code %)) (:errors bad-res)))
        (is (not (string/includes? (pr-str (:errors bad-res)) "/secret/a.md")))
        (is (result/ok? ok-res))))))

(defspec acyclic-chain-graphs-validate-and-match-blast-radius 40
  (prop/for-all [len (gen/choose 1 8)]
                (let [ids (mapv #(str "n-" %) (range len))
                      nodes (into {}
                                  (map-indexed
                                   (fn [i nid]
                                     [nid (cond-> {:id nid
                                                   :verification_status :unsupported}
                                            (pos? i) (assoc :traces_to [(nth ids (dec i))]))])
                                   ids))
                      g {:nodes nodes}
                      res (graph/validate-graph g)
                      blast (graph/blast-radius g (first ids))]
                  (and (result/ok? res)
                       (= (vec (sort ids)) (:nodes blast))))))

(defspec simple-cycles-are-always-rejected-with-closed-path 40
  (prop/for-all [len (gen/choose 1 6)]
                (let [ids (mapv #(str "c-" %) (range len))
                      nodes (into {}
                                  (map-indexed
                                   (fn [i nid]
                                     [nid {:traces_to [(nth ids (mod (inc i) len))]}])
                                   ids))
                      res (graph/validate-graph {:nodes nodes})
                      cycle-err (first (:errors res))
                      cpath (:cycle cycle-err)]
                  (and (result/err? res)
                       (= :graph/cycle (:code cycle-err))
                       (= (first cpath) (last cpath))
                       (= (inc len) (count cpath))))))

(deftest negative-evidence-absence-mode-invariants-test
  (let [sources {"src-catalog" {:witness {:witness_id "w-cat"
                                          :kind :web_doc
                                          :url "https://example.org/flags"}}
                 "src-doc" {:witness {:witness_id "w-doc"
                                      :kind :web_doc
                                      :url "https://example.org/doc"}}}
        valid-g {:sources sources
                 :nodes {"n-unsupported" {:id "n-unsupported"
                                          :claim "Flag --foo is unsupported."
                                          :verification_status :unsupported
                                          :citations [{:source_id "src-catalog"
                                                       :mode :absence
                                                       :verification_status :unsupported
                                                       :notes "Omitted from exhaustive flag catalog."}]}
                         "n-partial" {:id "n-partial"
                                      :claim "Supports A, lacks B."
                                      :verification_status :partial
                                      :citations [{:source_id "src-doc"
                                                   :mode :cite
                                                   :verification_status :verified}
                                                  {:source_id "src-catalog"
                                                   :mode :absence
                                                   :verification_status :unsupported}]}
                         "n-omitted-status" {:id "n-omitted-status"
                                             :claim "Status omitted on both node and citation."
                                             :citations [{:source_id "src-catalog"
                                                          :mode :absence}]}}}]
    (testing "allows mode: absence on unsupported, partial, and omitted status and preserves mode in pairs and provenance"
      (let [res (graph/validate-graph valid-g)
            pairs (graph/claim-source-pairs valid-g)
            prov (emit-prov/build-report {:works {}
                                          :sources sources
                                          :witnesses {}
                                          :records [{:id "n-unsupported"
                                                     :kind :prose
                                                     :declared_disposition :included
                                                     :disposition :included
                                                     :verification_status :unsupported
                                                     :citations [{:source_id "src-catalog"
                                                                  :mode :absence
                                                                  :verification_status :unsupported}]}]})]
        (is (result/ok? res) (pr-str res))
        (is (= :absence (some #(when (= "n-unsupported" (:node_id %)) (:mode %)) (:pairs pairs))))
        (is (= :absence (some #(when (and (= "n-partial" (:node_id %))
                                          (= "src-catalog" (:source_id %)))
                                 (:mode %))
                              (:pairs pairs))))
        (is (= :absence (some #(when (= "n-omitted-status" (:node_id %)) (:mode %)) (:pairs pairs))))
        (is (= :absence (get-in prov [:nodes 0 :citations 0 :mode])))
        (is (result/ok? (emit-prov/validate-report prov)))))

    (testing "rejects mode: absence on verified and unverified nodes and citations"
      (let [verified-node (graph/validate-graph
                           {:sources sources
                            :nodes {"n-v" {:id "n-v"
                                           :verification_status :verified
                                           :citations [{:source_id "src-catalog"
                                                        :mode :absence}]}}})
            verified-cit (graph/validate-graph
                          {:sources sources
                           :nodes {"n-p" {:id "n-p"
                                          :verification_status :partial
                                          :citations [{:source_id "src-catalog"
                                                       :mode :absence
                                                       :verification_status :verified}]}}})
            unverified-node (graph/validate-graph
                             {:sources sources
                              :nodes {"n-u" {:id "n-u"
                                             :verification_status :unverified
                                             :citations [{:source_id "src-catalog"
                                                          :mode :absence}]}}})
            unverified-cit (graph/validate-graph
                            {:sources sources
                             :nodes {"n-u-cit" {:id "n-u-cit"
                                                :citations [{:source_id "src-catalog"
                                                             :mode :absence
                                                             :verification_status :unverified}]}}})
            resolve-bad (graph/resolve-citation {:sources sources}
                                                {:source_id "src-catalog"
                                                 :mode :absence
                                                 :verification_status :verified})
            resolve-bad-unverified (graph/resolve-citation {:sources sources}
                                                           {:source_id "src-catalog"
                                                            :mode :absence
                                                            :verification_status :unverified})
            resolve-ok (graph/resolve-citation {:sources sources}
                                               {:source_id "src-catalog"
                                                :mode :absence
                                                :verification_status :unsupported})]
        (is (result/err? verified-node))
        (is (some #(= :graph/invalid-absence-mode (:code %)) (:errors verified-node)))
        (is (result/err? verified-cit))
        (is (some #(= :graph/invalid-absence-mode (:code %)) (:errors verified-cit)))
        (is (result/err? unverified-node))
        (is (some #(= :graph/invalid-absence-mode (:code %)) (:errors unverified-node)))
        (is (result/err? unverified-cit))
        (is (some #(= :graph/invalid-absence-mode (:code %)) (:errors unverified-cit)))
        (is (result/err? resolve-bad))
        (is (= :graph/invalid-absence-mode (-> resolve-bad :errors first :code)))
        (is (result/err? resolve-bad-unverified))
        (is (= :graph/invalid-absence-mode (-> resolve-bad-unverified :errors first :code)))
        (is (result/ok? resolve-ok))))))

(deftest output-scope-overlay-propagation-test
  (let [base-scope {:kind :columns :delimiter :whitespace :columns [1 2]}
        override-scope {:kind :border_section :start "Flags:\n" :end "\nEndFlags"}
        sources {"src-cli" {:path "snapshots/cli.txt"
                            :output_scope base-scope
                            :witness {:witness_id "w-cli"
                                      :kind :local_cli
                                      :command ["tool" "info"]}
                            :hashes {:file_sha256 sha-a
                                     :quote_sha256 sha-b}}}]
    (testing "inherits source output_scope and allows whole-projection anchor without span"
      (let [res (graph/resolve-citation {:sources sources}
                                        {:source_id "src-cli" :mode :cite})]
        (is (result/ok? res) (pr-str res))
        (is (= base-scope (:output_scope (:value res))))
        (is (= base-scope (get-in res [:value :anchor :output_scope])))
        (is (= sha-b (get-in res [:value :hashes :quote_sha256])))))

    (testing "overriding output_scope invalidates inherited quote_sha256 while preserving file_sha256"
      (let [res-missing-quote (graph/resolve-citation {:sources sources}
                                                      {:source_id "src-cli"
                                                       :mode :cite
                                                       :output_scope override-scope})
            res-with-quote (graph/resolve-citation {:sources sources}
                                                   {:source_id "src-cli"
                                                    :mode :cite
                                                    :output_scope override-scope
                                                    :hashes {:quote_sha256 sha-c}})]
        (is (result/err? res-missing-quote))
        (is (result/ok? res-with-quote) (pr-str res-with-quote))
        (is (= override-scope (:output_scope (:value res-with-quote))))
        (is (= {:file_sha256 sha-a :quote_sha256 sha-c}
               (:hashes (:value res-with-quote))))))))

(deftest volatility-profiles-and-level2-boundary-validation-test
  (let [profiles {"docs-site" {:extends "volatile-web"
                               :html_exclude ["nav.toc" ".copy-button"]}
                  "docs-pricing" {:extends "docs-site"
                                  :html_exclude_extra [".currency-toggle"]}}
        web-witness {:witness_id "w-web"
                     :kind :web_doc
                     :url "https://example.org/spec"
                     :snapshot_sha256 sha-a}
        cli-witness {:witness_id "w-cli"
                     :kind :local_cli
                     :command ["tool" "info"]
                     :snapshot_sha256 sha-a}
        sources {"web-volatile" {:path "snapshots/spec.html"
                                 :profile "docs-pricing"
                                 :witness web-witness}
                 "web-with-default" {:path "snapshots/spec.html"
                                     :profile "docs-site"
                                     :container {:kind :html_element :selector "article#main"}
                                     :span {:exact "quoted" :match_mode :rendered_text}
                                     :hashes {:file_sha256 sha-a
                                              :container_exact_sha256 sha-b
                                              :container_norm_sha256 sha-c
                                              :quote_sha256 sha-d}
                                     :witness (assoc web-witness :witness_id "w-web-2")}
                 "cli-volatile" {:path "snapshots/cli.txt"
                                 :profile "volatile-cli"
                                 :witness cli-witness}}]
    (testing "accepts valid profile chains, container-scoped and output_scope-scoped citations, unanchored/snapshot-only witnesses, and explicit outer_churn: report override"
      (let [res (graph/validate-graph
                 {:profiles profiles
                  :sources sources
                  :nodes {"n-html" {:id "n-html"
                                    :verification_status :verified
                                    :citations [{:source_id "web-volatile"
                                                 :mode :cite
                                                 :container {:kind :html_element :selector "main"}
                                                 :span {:exact "hello" :match_mode :rendered_text}
                                                 :hashes {:file_sha256 sha-a
                                                          :container_exact_sha256 sha-b
                                                          :container_norm_sha256 sha-c
                                                          :quote_sha256 sha-d}}]}
                          "n-cli" {:id "n-cli"
                                   :verification_status :verified
                                   :citations [{:source_id "cli-volatile"
                                                :mode :cite
                                                :output_scope {:kind :border_section :start "a" :end "b"}
                                                :hashes {:file_sha256 sha-a
                                                         :quote_sha256 sha-d}}]}
                          "n-whole-override" {:id "n-whole-override"
                                              :verification_status :verified
                                              :citations [{:source_id "web-volatile"
                                                           :mode :cite
                                                           :check_policy {:outer_churn :report}
                                                           :span {:exact "hello" :match_mode :raw_markdown}
                                                           :hashes {:file_sha256 sha-a
                                                                    :quote_sha256 sha-d}}]}
                          "n-snap-only" {:id "n-snap-only"
                                         :verification_status :verified
                                         :citations [{:source_id "web-volatile" :mode :cite}
                                                     {:source_id "cli-volatile" :mode :cite}]}}})]
        (is (result/ok? res) (pr-str res))))

    (testing "rejects anchored whole-file citation under outer_churn: suppress"
      (let [res (graph/validate-graph
                 {:profiles profiles
                  :sources sources
                  :nodes {"n-bad" {:id "n-bad"
                                   :verification_status :verified
                                   :citations [{:source_id "web-volatile"
                                                :mode :cite
                                                :span {:exact "hello" :match_mode :raw_markdown}
                                                :hashes {:file_sha256 sha-a
                                                         :quote_sha256 sha-d}}]}}})]
        (is (result/err? res))
        (is (some #(= :graph/suppress-requires-level2-boundary (:code %)) (:errors res)))))

    (testing "rejects unknown profile aliases and extends cycles with canonical cycle path"
      (let [bad-src (graph/validate-graph
                     {:sources {"s1" {:profile "no-such-profile"
                                      :witness web-witness}}})
            bad-ext (graph/validate-graph
                     {:profiles {"p1" {:extends "missing"}}
                      :sources {}})
            self-cyc (graph/validate-graph
                      {:profiles {"loop" {:extends "loop"}}
                       :sources {}})
            multi-cyc (graph/validate-graph
                       {:profiles {"c" {:extends "a"}
                                   "a" {:extends "b"}
                                   "b" {:extends "c"}}
                        :sources {}})]
        (is (result/err? bad-src))
        (is (some #(= :graph/unknown-profile (:code %)) (:errors bad-src)))
        (is (result/err? bad-ext))
        (is (some #(= :graph/unknown-profile (:code %)) (:errors bad-ext)))
        (is (result/err? self-cyc))
        (is (= ["loop" "loop"] (:cycle (first (:errors self-cyc)))))
        (is (result/err? multi-cyc))
        (is (= ["a" "b" "c" "a"] (:cycle (first (:errors multi-cyc)))))))

    (testing "overlay-citation invalidates inherited Level 2/3 hashes when citation check_policy or inherit_exclude alters extraction rules, but preserves hashes on reporting-only outer_churn override"
      (let [report-only (graph/resolve-citation
                         {:profiles profiles :sources sources}
                         {:source_id "web-with-default"
                          :mode :cite
                          :check_policy {:outer_churn :report}})
            extra-no-hashes (graph/resolve-citation
                             {:profiles profiles :sources sources}
                             {:source_id "web-with-default"
                              :mode :cite
                              :check_policy {:html_exclude_extra [".banner"]}})
            extra-with-hashes (graph/resolve-citation
                               {:profiles profiles :sources sources}
                               {:source_id "web-with-default"
                                :mode :cite
                                :check_policy {:html_exclude_extra [".banner"]}
                                :hashes {:container_exact_sha256 sha-c
                                         :container_norm_sha256 sha-d
                                         :quote_sha256 sha-b}})
            opt-out-no-hashes (graph/resolve-citation
                               {:profiles profiles :sources sources}
                               {:source_id "web-with-default"
                                :mode :cite
                                :container {:kind :html_element
                                            :selector "article#main"
                                            :inherit_exclude false}})]
        (is (result/ok? report-only) (pr-str report-only))
        (is (= sha-b (get-in report-only [:value :hashes :container_exact_sha256])))
        (is (result/err? extra-no-hashes))
        (is (result/ok? extra-with-hashes) (pr-str extra-with-hashes))
        (is (= sha-a (get-in extra-with-hashes [:value :hashes :file_sha256])))
        (is (= sha-c (get-in extra-with-hashes [:value :hashes :container_exact_sha256])))
        (is (result/err? opt-out-no-hashes))))))
