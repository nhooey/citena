(ns citena.drift-test
  (:require
   [citena.anchor :as anchor]
   [citena.defaults :as defaults]
   [citena.drift :as drift]
   [citena.hash :as hash]
   [citena.result :as result]
   [citena.schema :as schema]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]))

(def ^:private base-doc
  (str "# Guide\n\n"
       "First line of prose\n"
       "with the pinned quote here.\n\n"
       "```python\n"
       "if True:\n"
       "    return 1\n"
       "```\n"))

(defn- pin-anchor
  [doc container span]
  (let [res (anchor/resolve-anchor doc {:container container :span span})]
    (assert (result/ok? res) (pr-str res))
    (:hashes (:value res))))

(deftest classification-table-covers-all-16-boolean-tuples-test
  (is (= 16 (count drift/classification-table)))
  (doseq [f [true false]
          ce [true false]
          cn [true false]
          q [true false]]
    (let [{:keys [status rewrap_only]} (drift/classify-hashes f ce cn q)]
      (cond
        (not q) (is (= :quote-drift status))
        (and f ce cn q) (is (= :fresh status))
        (and (not f) ce cn q) (is (= :ambient-update status))
        (and (not ce) cn q) (do (is (= :context-drift status))
                                (is (true? rewrap_only)))
        :else (do (is (= :context-drift status))
                  (is (false? rewrap_only)))))))

(deftest four-state-drift-matrix-and-rewrap-test
  (let [container {:kind :paragraph :heading_path ["guide"] :index 0}
        span {:exact "pinned quote" :match_mode :raw_markdown}
        pinned (pin-anchor base-doc container span)
        citation {:citation_id "cit-1"
                  :source_id "src-doc"
                  :path "docs/guide.md"
                  :container container
                  :span span
                  :hashes pinned}
        ambient-doc (str base-doc "\n# Appendix\n\nUnrelated change.\n")
        rewrap-doc (string/replace base-doc
                                   "First line of prose\nwith the pinned quote here."
                                   "First line of prose with the pinned quote here.")
        semantic-doc (string/replace base-doc
                                     "First line of prose"
                                     "Revised opening line")
        quote-changed-doc (string/replace base-doc
                                          "pinned quote"
                                          "changed quote")]
    (testing "fresh"
      (let [report (drift/evaluate-drift [citation]
                                         {:source-store (constantly base-doc)})
            item (first (:results report))]
        (is (= :fresh (:status item)))
        (is (false? (:failed item)))
        (is (result/ok? (schema/validate :citena/DriftReport report)))))

    (testing "ambient-update"
      (let [report (drift/evaluate-drift [citation]
                                         {:source-store (constantly ambient-doc)})
            item (first (:results report))]
        (is (= :ambient-update (:status item)))
        (is (false? (:failed item)))
        (is (result/ok? (schema/validate :citena/DriftReport report)))))

    (testing "context-drift rewrap-only vs strict"
      (let [strict-report (drift/evaluate-drift [citation]
                                                {:strict? true
                                                 :source-store (constantly rewrap-doc)})
            relaxed-report (drift/evaluate-drift [citation]
                                                 {:strict? false
                                                  :source-store (constantly rewrap-doc)})
            strict-item (first (:results strict-report))
            relaxed-item (first (:results relaxed-report))]
        (is (= :context-drift (:status strict-item)))
        (is (= :rewrap-only (:reason strict-item)))
        (is (true? (:rewrap_only strict-item)))
        (is (true? (:failed strict-item)))
        (is (false? (:failed relaxed-item)))
        (is (result/ok? (schema/validate :citena/DriftReport strict-report)))))

    (testing "context-drift semantic edit"
      (let [report (drift/evaluate-drift [citation]
                                         {:strict? true
                                          :source-store (constantly semantic-doc)})
            item (first (:results report))]
        (is (= :context-drift (:status item)))
        (is (= :semantic-edit (:reason item)))
        (is (false? (:rewrap_only item)))
        (is (true? (:failed item)))))

    (testing "quote-drift carries unified diff and fails even when not strict"
      (let [report (drift/evaluate-drift [(assoc citation :pinned_container_text "First line of prose\nwith the pinned quote here.")]
                                         {:strict? false
                                          :source-store (constantly quote-changed-doc)})
            item (first (:results report))]
        (is (= :quote-drift (:status item)))
        (is (true? (:failed item)))
        (is (string/includes? (get-in item [:diff :diff]) "--- pinned/docs/guide.md"))
        (is (string/includes? (get-in item [:diff :diff]) "+++ current/docs/guide.md"))
        (is (result/ok? (schema/validate :citena/DriftReport report)))))))

(deftest code-container-indentation-edit-is-semantic-not-rewrap-test
  (let [container {:kind :fenced_code :heading_path ["guide"] :index 0}
        span {:exact "return 1" :match_mode :raw_markdown}
        pinned (pin-anchor base-doc container span)
        citation {:source_id "src-doc"
                  :path "docs/guide.md"
                  :container container
                  :span span
                  :hashes pinned}
        indented-doc (string/replace base-doc "    return 1" "  return 1")
        report (drift/evaluate-drift [citation] {:source-store (constantly indented-doc)})
        item (first (:results report))]
    (is (= :context-drift (:status item)))
    (is (= :semantic-edit (:reason item)))
    (is (false? (:rewrap_only item)))))

(deftest whole-file-and-sources-overlay-test
  (let [toml "[sec]\nval = 1\n"
        span {:exact "val = 1" :match_mode :raw_markdown}
        hashes (pin-anchor toml nil span)
        sources {"src-toml" {:witness {:witness_id "w-git"
                                       :kind :git_span
                                       :repo "https://example.org/r.git"
                                       :rev "abcdef1234567"
                                       :path "cfg.toml"}
                             :span span}}
        citation {:source_id "src-toml"
                  :hashes hashes}
        ambient-toml "[sec]\nval = 1\nother = 2\n"
        report (drift/evaluate-drift [citation]
                                     {:sources sources
                                      :source-store (fn [sid p _]
                                                      (when (and (= sid "src-toml") (= p "cfg.toml"))
                                                        ambient-toml))})
        item (first (:results report))]
    (is (= :ambient-update (:status item)))
    (is (true? (:whole_file item)))
    (is (false? (:failed item)))
    (is (result/ok? (schema/validate :citena/DriftReport report)))))

(deftest rejected-passage-revision-alert-test
  (let [container {:kind :paragraph :heading_path ["guide"] :index 0}
        span {:exact "pinned quote" :match_mode :raw_markdown}
        pinned (pin-anchor base-doc container span)
        citation {:source_id "src-doc"
                  :path "docs/guide.md"
                  :disposition :rejected
                  :container container
                  :span span
                  :hashes pinned}
        changed-doc (string/replace base-doc "pinned quote" "revised advice")
        report (drift/evaluate-drift [citation]
                                     {:source-store (constantly changed-doc)})
        ambient-report (drift/evaluate-drift [citation]
                                             {:source-store (constantly (str base-doc "\nExtra.\n"))})]
    (is (true? (:rejected_alert (first (:results report)))))
    (is (= 1 (get-in report [:summary :rejected_alerts])))
    (is (not (:rejected_alert (first (:results ambient-report)))))))

(deftest watch-gap-detection-test
  (let [gaps (drift/detect-watch-gaps
              [{:source_id "src-docs"
                :patterns ["docs/**/*.md" "**/*.txt"]
                :pinned-paths #{"docs/a.md" "docs/b.md"}
                :pinned-hashes {"docs/a.md" (hash/sha256-string "old")
                                "docs/b.md" (hash/sha256-string "same")}}]
              {"src-docs" {"docs/a.md" "new"
                           "docs/b.md" "same"
                           "docs/sub/c.md" "brand new"
                           "root.txt" "top-level"
                           "notes/ignored.log" "skip"}})]
    (is (= [{:source_id "src-docs" :path "docs/a.md" :pattern "docs/**/*.md" :change :modified}
            {:source_id "src-docs" :path "docs/sub/c.md" :pattern "docs/**/*.md" :change :added}
            {:source_id "src-docs" :path "root.txt" :pattern "**/*.txt" :change :added}]
           gaps)))

  (testing "empty :pinned-paths does not mask :pinned-hashes keys"
    (let [gaps (drift/detect-watch-gaps
                [{:source_id "s"
                  :patterns ["docs/*.md"]
                  :pinned-paths #{}
                  :pinned-hashes {"docs/a.md" (hash/sha256-string "v1")}}]
                {"s" {"docs/a.md" "v1"}})]
      (is (empty? gaps))))

  (testing "collapses repeated globstars and disables gaps when :watch-gaps? false"
    (let [gaps (drift/detect-watch-gaps
                [{:source_id "s"
                  :patterns ["a/**/**/**/**/b/**/*.md"]
                  :pinned-paths #{}}]
                {"s" {"a/b/c.md" "new"}})
          report (drift/evaluate-drift []
                                       {:watch-gaps? false
                                        :watch [{:source_id "s" :patterns ["**/*.md"] :pinned-paths #{}}]
                                        :source-inventory {"s" {"new.md" "x"}}})]
      (is (= 1 (count gaps)))
      (is (empty? (:watch_gaps report)))))

  (testing "handles multi-globstar, brace alternations, brace-nested globstars, and snake_case watch entries"
    (let [gaps (drift/detect-watch-gaps
                [{:source_id "s"
                  :patterns ["docs/**/*.{md,txt}"
                             "a/**/b/**/c/**/d/**/e/**/f/**/*.md"
                             "{x/**/y,z}/*.md"
                             "{**/top,alt}/*.txt"]
                  :pinned_paths ["docs/pinned.md"]
                  :pinned_hashes {"docs/pinned.md" (hash/sha256-string "same")}}]
                {"s" {"docs/pinned.md" "same"
                      "docs/root.md" "a"
                      "docs/deep/nested/file.txt" "b"
                      "a/b/c/d/e/f/leaf.md" "c"
                      "a/1/b/2/c/3/d/4/e/5/f/6/leaf.md" "d"
                      "x/y/hit.md" "e"
                      "x/mid/y/hit.md" "f"
                      "top/direct.txt" "g"
                      "sub/top/nested.txt" "h"}})]
      (is (= #{"docs/root.md"
               "docs/deep/nested/file.txt"
               "a/b/c/d/e/f/leaf.md"
               "a/1/b/2/c/3/d/4/e/5/f/6/leaf.md"
               "x/y/hit.md"
               "x/mid/y/hit.md"
               "top/direct.txt"
               "sub/top/nested.txt"}
             (set (map :path gaps))))))

  (testing "combines 5+ top-level globstars with multiple brace-nested globstars without burning budget"
    (let [pattern "a/**/b/**/c/**/d/**/e/**/{x/**/y,z}/{p/**/q,r}.md"
          gaps (drift/detect-watch-gaps
                [{:source_id "s"
                  :patterns [pattern]
                  :pinned_paths []}]
                {"s" {"a/b/c/d/e/x/y/p/q.md" "v1"
                      "a/1/b/2/c/3/d/4/e/5/x/mid/y/p/mid/q.md" "v2"
                      "a/b/c/d/e/z/r.md" "v3"
                      "a/b/c/d/e/x/y/other.txt" "skip"}})]
      (is (= #{"a/b/c/d/e/x/y/p/q.md"
               "a/1/b/2/c/3/d/4/e/5/x/mid/y/p/mid/q.md"
               "a/b/c/d/e/z/r.md"}
             (set (map :path gaps))))))

  (testing "validate-glob-pattern rejects malformed globs and detect-watch-gaps stays safe"
    (doseq [bad ["docs/[unclosed.md" "{a,b" "{a,{b,c}}"]]
      (let [res (drift/validate-glob-pattern bad)]
        (is (result/err? res) (pr-str bad))
        (is (= :watch/invalid-glob (-> res :errors first :code)) (pr-str bad))))
    (is (result/ok? (drift/validate-glob-pattern "docs/**/*.{md,txt}")))
    (is (empty? (drift/detect-watch-gaps
                 [{:source_id "s" :patterns ["docs/[unclosed.md"] :pinned_paths []}]
                 {"s" {"docs/a.md" "x"}})))))

(deftest drift-error-paths-and-copyrighted-redaction-test
  (let [path-placeholder (:redacted_path_placeholder (defaults/section :privacy))
        excerpt-placeholder (:redacted_excerpt_placeholder (defaults/section :privacy))
        container {:kind :paragraph :heading_path ["secret-heading"] :index 0}
        span {:exact "pinned quote" :match_mode :raw_markdown}
        pinned (pin-anchor base-doc {:kind :paragraph :heading_path ["guide"] :index 0} span)
        priv-sources {"src-priv" {:witness {:witness_id "w-local"
                                            :kind :local_file
                                            :path "/secret/notes.md"}}
                      "src-copy" {:witness {:witness_id "w-copy"
                                            :kind :bibliographic
                                            :copyrighted true}}}
        missing-file-report (drift/evaluate-drift [{:source_id "src-priv"
                                                    :container container
                                                    :span span
                                                    :hashes pinned}]
                                                  {:sources priv-sources
                                                   :source-store (constantly nil)})
        missing-container-report (drift/evaluate-drift [{:source_id "src-priv"
                                                         :container container
                                                         :span span
                                                         :hashes pinned}]
                                                       {:sources priv-sources
                                                        :source-store (constantly base-doc)})
        source-missing-report (drift/evaluate-drift [{:source_id "unknown-src"
                                                      :span span
                                                      :hashes pinned}]
                                                    {:sources priv-sources
                                                     :source-store (constantly base-doc)})
        invalid-anchor-report (drift/evaluate-drift [{:source_id "src-copy"
                                                      :container {:kind :line_range :start 1 :end 2}
                                                      :span span
                                                      :hashes pinned}]
                                                    {:sources priv-sources
                                                     :source-store (constantly base-doc)})
        missing-span-report (drift/evaluate-drift [{:source_id "src-copy"
                                                    :container {:kind :paragraph :heading_path ["guide"] :index 0}
                                                    :span {:exact "absent text" :match_mode :raw_markdown}
                                                    :hashes pinned}]
                                                  {:sources priv-sources
                                                   :source-store (constantly base-doc)})
        ambiguous-span-report (drift/evaluate-drift [{:source_id "src-copy"
                                                      :container {:kind :paragraph :heading_path ["guide"] :index 0}
                                                      :span {:exact "dup" :match_mode :raw_markdown}
                                                      :hashes pinned}]
                                                    {:sources priv-sources
                                                     :source-store (constantly "# Guide\n\ndup dup\n")})
        border-mismatch-report (drift/evaluate-drift [{:source_id "src-copy"
                                                       :container {:kind :paragraph :heading_path ["guide"] :index 0}
                                                       :span {:exact "pinned quote" :prefix "wrong " :match_mode :raw_markdown}
                                                       :hashes pinned}]
                                                     {:sources priv-sources
                                                      :source-store (constantly base-doc)})
        mf-item (first (:results missing-file-report))
        mc-item (first (:results missing-container-report))
        copy-item (first (:results missing-span-report))]
    (is (= :missing-file (:reason mf-item)))
    (is (= path-placeholder (:path mf-item)))
    (is (not (string/includes? (pr-str mf-item) "/secret/notes.md")))
    (is (result/ok? (schema/validate :citena/DriftReport missing-file-report)))
    (is (= :missing-container (:reason mc-item)))
    (is (not (string/includes? (pr-str mc-item) "secret-heading")))
    (is (not (string/includes? (pr-str mc-item) "/secret/notes.md")))
    (is (result/ok? (schema/validate :citena/DriftReport missing-container-report)))
    (is (= :source-missing (:reason (first (:results source-missing-report)))))
    (is (= :invalid-anchor (:reason (first (:results invalid-anchor-report)))))
    (is (= :missing-span (:reason copy-item)))
    (is (= excerpt-placeholder (get-in copy-item [:diff :diff])))
    (is (true? (:redacted copy-item)))
    (is (= :ambiguous-span (:reason (first (:results ambiguous-span-report)))))
    (is (= :border-mismatch (:reason (first (:results border-mismatch-report)))))))

(deftest private-witness-diff-redaction-test
  (let [path-placeholder (:redacted_path_placeholder (defaults/section :privacy))
        excerpt-placeholder (:redacted_excerpt_placeholder (defaults/section :privacy))
        container {:kind :paragraph :heading_path ["guide"] :index 0}
        span {:exact "pinned quote" :match_mode :raw_markdown}
        pinned (pin-anchor base-doc container span)
        sources {"src-priv" {:witness {:witness_id "w-local"
                                       :kind :local_file
                                       :path "/secret/notes.md"}}}
        citation {:source_id "src-priv"
                  :container container
                  :span span
                  :hashes pinned}
        changed-doc (string/replace base-doc "pinned quote" "confidential update")
        redacted-report (drift/evaluate-drift [citation]
                                              {:sources sources
                                               :source-store (constantly changed-doc)})
        visible-report (drift/evaluate-drift [citation]
                                             {:sources sources
                                              :show-private true
                                              :source-store (constantly changed-doc)})
        redacted-item (first (:results redacted-report))
        visible-item (first (:results visible-report))]
    (is (= path-placeholder (:path redacted-item)))
    (is (= path-placeholder (get-in redacted-item [:witness :path])))
    (is (= excerpt-placeholder (get-in redacted-item [:diff :diff])))
    (is (= [excerpt-placeholder] (get-in redacted-item [:diff :lines])))
    (is (true? (:redacted redacted-item)))
    (is (result/ok? (schema/validate :citena/DriftReport redacted-report)))
    (is (= "/secret/notes.md" (:path visible-item)))
    (is (not (:redacted visible-item)))))

(deftest drift-namespace-is-strictly-isolated-from-recovery-test
  (let [ns-form (read-string (slurp "src/citena/drift.clj"))
        required-syms (->> ns-form
                           (filter #(and (list? %) (= :require (first %))))
                           (mapcat rest)
                           (map #(if (vector? %) (first %) %))
                           (set))
        imported-syms (->> ns-form
                           (filter #(and (list? %) (= :import (first %))))
                           (mapcat rest)
                           (mapcat #(if (list? %) (map (fn [c] (str (first %) "." c)) (rest %)) [(str %)]))
                           (set))]
    (is (not (contains? required-syms 'citena.recovery)))
    (is (not (some #(string/includes? % "diffmatchpatch") imported-syms)))))
