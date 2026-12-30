(ns citena.watch-test
  (:require
   [cheshire.core :as json]
   [citena.api :as api]
   [citena.hash :as hash]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.watch :as watch]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]))

(deftest file-glob-watch-kind-test
  (testing "defaults omitted :kind to :file_glob and preserves explicit :kind :file_glob"
    (let [entries [{:source_id "docs"
                    :patterns ["docs/**/*.md"]
                    :pinned_paths ["docs/a.md"]
                    :pinned_hashes {"docs/a.md" (hash/sha256-string "v1")}}
                   {:id "w-explicit"
                    :kind :file_glob
                    :source_id "notes"
                    :patterns ["*.txt"]
                    :pinned_paths []}]
          inventories {"docs" {"docs/a.md" "v2"
                               "docs/b.md" "new"}
                       "notes" {"todo.txt" "hello"}}
          gaps (watch/detect-watch-gaps entries inventories)]
      (is (= [{:source_id "docs" :path "docs/a.md" :pattern "docs/**/*.md" :change :modified}
              {:source_id "docs" :path "docs/b.md" :pattern "docs/**/*.md" :change :added}
              {:watch_id "w-explicit" :kind :file_glob :source_id "notes"
               :path "todo.txt" :pattern "*.txt" :change :added}]
             gaps))
      (doseq [g gaps]
        (is (result/ok? (schema/validate :citena/WatchGap g)))))))

(deftest vcs-refs-watch-kind-test
  (testing "detects :added, :deleted, :fast_forward, and :non_fast_forward across VCS-neutral refs and globs"
    (let [entries [{:id "w-refs"
                    :kind :vcs_refs
                    :source_id "upstream-repo"
                    :patterns ["refs/heads/*" "refs/tags/*" "bookmarks/*"]
                    :pinned_refs {"refs/heads/main" "1111111"
                                  "refs/heads/release" "2222222"
                                  "refs/heads/obsolete" "3333333"
                                  "refs/tags/v1.0.0" "4444444"
                                  "bookmarks/dev" "klyqmpuxvwz"
                                  "refs/pull/99/head" "9999999"}}]
          observations {"w-refs" {:refs {"refs/heads/main" "aaaaaaa"
                                         "refs/heads/release" "bbbbbbb"
                                         "refs/tags/v1.0.0" "4444444"
                                         "refs/tags/v1.1.0" "5555555"
                                         "bookmarks/dev" "zzzyyyxxx"
                                         "refs/pull/100/head" "8888888"}
                                  :ancestry {"aaaaaaa" #{"1111111"}
                                             "refs/heads/release" :non_fast_forward
                                             "zzzyyyxxx" #{"other-rev"}}}}
          gaps (watch/detect-watch-gaps entries {} {:watch-observations observations})]
      (is (= [{:watch_id "w-refs"
               :kind :vcs_refs
               :source_id "upstream-repo"
               :ref "bookmarks/dev"
               :pattern "bookmarks/*"
               :change :non_fast_forward
               :pinned_rev "klyqmpuxvwz"
               :observed_rev "zzzyyyxxx"
               :ancestry_status :non_fast_forward}
              {:watch_id "w-refs"
               :kind :vcs_refs
               :source_id "upstream-repo"
               :ref "refs/heads/main"
               :pattern "refs/heads/*"
               :change :fast_forward
               :pinned_rev "1111111"
               :observed_rev "aaaaaaa"
               :ancestry_status :fast_forward}
              {:watch_id "w-refs"
               :kind :vcs_refs
               :source_id "upstream-repo"
               :ref "refs/heads/obsolete"
               :pattern "refs/heads/*"
               :change :deleted
               :pinned_rev "3333333"}
              {:watch_id "w-refs"
               :kind :vcs_refs
               :source_id "upstream-repo"
               :ref "refs/heads/release"
               :pattern "refs/heads/*"
               :change :non_fast_forward
               :pinned_rev "2222222"
               :observed_rev "bbbbbbb"
               :ancestry_status :non_fast_forward}
              {:watch_id "w-refs"
               :kind :vcs_refs
               :source_id "upstream-repo"
               :ref "refs/tags/v1.1.0"
               :pattern "refs/tags/*"
               :change :added
               :observed_rev "5555555"}]
             gaps))
      (doseq [g gaps]
        (is (result/ok? (schema/validate :citena/WatchGap g))))))

  (testing "treats ref update without ancestry proof as :non_fast_forward with :ancestry_status :unknown"
    (let [gaps (watch/detect-watch-gaps
                [{:kind :vcs_refs
                  :source_id "repo"
                  :pinned_refs {"refs/heads/main" "1111111"}}]
                {"repo" {"refs.json" (json/generate-string {"refs/heads/main" "2222222"})}})]
      (is (= 1 (count gaps)))
      (is (= :non_fast_forward (:change (first gaps))))
      (is (= :unknown (:ancestry_status (first gaps)))))))

(deftest thread-watch-kind-test
  (testing "detects :state_changed, :labels_changed, and :comments_added from canonical ThreadSnapshot"
    (let [snapshot-json (json/generate-string
                         {:state "closed"
                          :state_reason "completed"
                          :labels ["bug" "released"]
                          :draft false
                          :merged_at "2026-04-02T10:00:00Z"
                          :body "Thread body"
                          :comments [{:id 100 :author "alice" :created_at "2026-04-01T10:00:00Z" :body "first"}
                                     {:id 101 :author "bob" :created_at "2026-04-01T11:00:00Z" :body "second"}
                                     {:id 102 :author "carol" :created_at "2026-04-02T09:00:00Z" :body "third"}]})
          entries [{:id "w-thread-1"
                    :kind :thread
                    :source_id "pr-42"
                    :path "threads/pr-42.json"
                    :watermark {:state "open"
                                :labels ["bug" "triage"]
                                :draft true
                                :merged_at nil
                                :last_comment_id 100
                                :comment_count 1}}]
          gaps (watch/detect-watch-gaps entries {"pr-42" {"threads/pr-42.json" snapshot-json}})]
      (is (= 3 (count gaps)))
      (is (= [:comments_added :labels_changed :state_changed] (mapv :change gaps)))
      (let [by-change (into {} (map (juxt :change identity)) gaps)]
        (is (= 2 (get-in by-change [:comments_added :details :added_count])))
        (is (= 102 (get-in by-change [:comments_added :details :observed_last_comment_id])))
        (is (= {:added ["released"] :removed ["triage"]}
               (get-in by-change [:labels_changed :details])))
        (is (= {:pinned {:state "open" :draft true :merged_at nil}
                :observed {:state "closed" :draft false :merged_at "2026-04-02T10:00:00Z"}}
               (get-in by-change [:state_changed :details]))))
      (doseq [g gaps]
        (is (result/ok? (schema/validate :citena/WatchGap g))))))

  (testing "returns no gaps when ThreadSnapshot matches pinned watermark"
    (let [snap {:state "open"
                :labels ["triage" "bug"]
                :draft false
                :merged_at nil
                :body "Body"
                :comments [{:id "msg-1" :author "alice" :created_at "2026-04-01T00:00:00Z" :body "hi"}]}
          gaps (watch/detect-watch-gaps
                [{:kind :thread
                  :source_id "list-thread"
                  :watermark {:state "open"
                              :labels ["bug" "triage"]
                              :draft false
                              :merged_at nil
                              :last_comment_id "msg-1"
                              :comment_count 1}}]
                {}
                {:watch-observations {"list-thread" snap}})]
      (is (empty? gaps)))))

(deftest json-collection-watch-kind-test
  (testing "detects :added, :modified, and :removed keyed items via RFC 6901 pointer and JCS digests"
    (let [item-a-v1 {"id" "repo-a" "stars" 10}
          item-a-v2 {"stars" 11 "id" "repo-a"}
          item-b {"id" "repo-b" "stars" 5}
          item-c {"id" "repo-c" "stars" 1}
          sha-a-v1 (hash/sha256-string (hash/canonical-json item-a-v1))
          sha-b (hash/sha256-string (hash/canonical-json item-b))
          sha-d (hash/sha256-string (hash/canonical-json {"id" "repo-d"}))
          feed-json (json/generate-string {"items" [item-a-v2 item-b item-c]})
          entries [{:id "w-repos"
                    :kind :json_collection
                    :source_id "org-feed"
                    :path "feeds/repos.json"
                    :pointer "/items"
                    :key_field "id"
                    :pinned_keys ["repo-a" "repo-b" "repo-d"]
                    :pinned_hashes {"repo-a" sha-a-v1
                                    "repo-b" sha-b
                                    "repo-d" sha-d}}]
          gaps (watch/detect-watch-gaps
                entries
                {}
                {:source-store (fn [{:keys [source-id path]}]
                                 (when (and (= "org-feed" source-id) (= "feeds/repos.json" path))
                                   feed-json))})]
      (is (= 3 (count gaps)))
      (is (= [["repo-a" :modified]
              ["repo-c" :added]
              ["repo-d" :removed]]
             (mapv (juxt :key :change) gaps)))
      (doseq [g gaps]
        (is (result/ok? (schema/validate :citena/WatchGap g)))))))

(deftest custom-watch-evaluator-and-lock-merge-integration-test
  (testing "merges watch.lock.yaml deterministically and dispatches custom :watch-evaluators through api/verify"
    (let [raw-files {"watch.yaml"
                     (str "schema_version: 1\n"
                          "watch:\n"
                          "  - id: w-thread\n"
                          "    kind: thread\n"
                          "    source_id: issue-1\n"
                          "    path: issue-1.json\n"
                          "  - id: w-custom\n"
                          "    kind: release_feed\n"
                          "    source_id: feed-1\n"
                          "    config:\n"
                          "      channel: stable\n")
                     "watch.lock.yaml"
                     (str "schema_version: 1\n"
                          "locks:\n"
                          "  w-thread:\n"
                          "    watermark:\n"
                          "      state: open\n"
                          "      comment_count: 1\n"
                          "  w-custom:\n"
                          "    pinned:\n"
                          "      latest_version: \"1.0.0\"\n")}
          loaded (api/load-project {:raw-files raw-files})
          custom-eval (fn [entry {:keys [watch-observations]}]
                        (let [obs (get watch-observations (:id entry))
                              pinned (get-in entry [:pinned :latest_version])]
                          (when (and obs (not= pinned obs))
                            [{:change :version_bumped
                              :details {:pinned pinned :observed obs}}])))
          ;; Matching baseline -> 0 gaps, verify passes.
          ok-res (api/verify
                  (:value loaded)
                  {:strict? true
                   :source-store {"issue-1" {"issue-1.json" (json/generate-string
                                                             {:state "open"
                                                              :body "b"
                                                              :comments [{:id 1 :author "a" :created_at "2026-04-01" :body "c"}]})}}
                   :watch-observations {"w-custom" "1.0.0"}
                   :watch-evaluators {:release_feed custom-eval}})
          ;; Changed thread + bumped custom feed -> 2 gaps, strict verify fails with :watch_gaps.
          fail-res (api/verify
                    (:value loaded)
                    {:strict? true
                     :source-store {"issue-1" {"issue-1.json" (json/generate-string
                                                               {:state "closed"
                                                                :body "b"
                                                                :comments [{:id 1 :author "a" :created_at "2026-04-01" :body "c"}]})}}
                     :watch-observations {"w-custom" "1.1.0"}
                     :watch-evaluators {:release_feed custom-eval}})]
      (is (result/ok? loaded) (pr-str (:errors loaded)))
      (is (result/ok? ok-res) (pr-str (:errors ok-res)))
      (is (true? (get-in ok-res [:value :passed])))
      (is (zero? (get-in ok-res [:value :drift :summary :watch_gaps])))
      (is (result/ok? fail-res) (pr-str (:errors fail-res)))
      (is (false? (get-in fail-res [:value :passed])))
      (is (= 2 (get-in fail-res [:value :drift :summary :watch_gaps])))
      (is (some #{:watch_gaps} (get-in fail-res [:value :failures])))
      (is (= [:release_feed :thread]
             (mapv :kind (get-in fail-res [:value :drift :watch_gaps])))))))

(def ^:private gen-ref-token
  (gen/fmap #(str "refs/heads/branch-" %) (gen/choose 1 20)))

(def ^:private gen-rev-token
  (gen/fmap #(format "%08x" %) (gen/choose 1 1000000)))

(defspec vcs-refs-watch-order-independent-and-deterministic 40
  (prop/for-all [pinned-pairs (gen/vector (gen/tuple gen-ref-token gen-rev-token) 0 8)
                 observed-pairs (gen/vector (gen/tuple gen-ref-token gen-rev-token) 0 8)]
                (let [pinned (into {} pinned-pairs)
                      observed (into {} observed-pairs)
                      entry {:kind :vcs_refs :source_id "repo" :pinned_refs pinned}
                      gaps-1 (watch/detect-watch-gaps [entry] {} {:watch-observations {"repo" observed}})
                      gaps-2 (watch/detect-watch-gaps [entry] {} {:watch-observations {"repo" (into {} (reverse (seq observed)))}})
                      self-gaps (watch/detect-watch-gaps [entry] {} {:watch-observations {"repo" pinned}})]
                  (and (= gaps-1 gaps-2)
                       (empty? self-gaps)
                       (every? #(result/ok? (schema/validate :citena/WatchGap %)) gaps-1)))))

(defspec json-collection-watch-order-independent-and-deterministic 40
  (prop/for-all [ids (gen/vector-distinct (gen/fmap #(str "item-" %) (gen/choose 1 20)) {:min-elements 0 :max-elements 8})
                 vals-v (gen/vector (gen/choose 0 50) 8)]
                (let [items (mapv (fn [id v] {"id" id "val" v}) ids vals-v)
                      pinned-hashes (into {} (map (fn [it] [(get it "id") (hash/sha256-string (hash/canonical-json it))])) items)
                      entry {:kind :json_collection
                             :source_id "feed"
                             :pointer "/items"
                             :key_field "id"
                             :pinned_keys (vec (keys pinned-hashes))
                             :pinned_hashes pinned-hashes}
                      same-gaps (watch/detect-watch-gaps [entry] {} {:watch-observations {"feed" {"items" (vec (reverse items))}}})
                      added-item {"id" "item-extra" "val" 999}
                      g1 (watch/detect-watch-gaps [entry] {} {:watch-observations {"feed" {"items" (conj items added-item)}}})
                      g2 (watch/detect-watch-gaps [entry] {} {:watch-observations {"feed" {"items" (vec (reverse (conj items added-item)))}}})]
                  (and (empty? same-gaps)
                       (= g1 g2)
                       (= 1 (count g1))
                       (= :added (:change (first g1)))))))
