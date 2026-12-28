(ns citena.drift-test
  (:require
   [citena.anchor :as anchor]
   [citena.defaults :as defaults]
   [citena.drift :as drift]
   [citena.hash :as hash]
   [citena.markdown.commonmark :as commonmark]
   [citena.parser :as parser]
   [citena.result :as result]
   [citena.schema :as schema]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]))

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
        (not q) (is (= :quote_drift status))
        (and f ce cn q) (is (= :fresh status))
        (and (not f) ce cn q) (is (= :ambient_update status))
        (and (not ce) cn q) (do (is (= :context_drift status))
                                (is (true? rewrap_only)))
        :else (do (is (= :context_drift status))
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
        quote_changed-doc (string/replace base-doc
                                          "pinned quote"
                                          "changed quote")]
    (testing "fresh"
      (let [report (drift/evaluate-drift [citation]
                                         {:source-store (constantly base-doc)})
            item (first (:results report))]
        (is (= :fresh (:status item)))
        (is (false? (:failed item)))
        (is (result/ok? (schema/validate :citena/DriftReport report)))))

    (testing "ambient_update"
      (let [report (drift/evaluate-drift [citation]
                                         {:source-store (constantly ambient-doc)})
            item (first (:results report))]
        (is (= :ambient_update (:status item)))
        (is (false? (:failed item)))
        (is (result/ok? (schema/validate :citena/DriftReport report)))))

    (testing "context_drift rewrap_only vs strict"
      (let [strict-report (drift/evaluate-drift [citation]
                                                {:strict? true
                                                 :source-store (constantly rewrap-doc)})
            relaxed-report (drift/evaluate-drift [citation]
                                                 {:strict? false
                                                  :source-store (constantly rewrap-doc)})
            strict-item (first (:results strict-report))
            relaxed-item (first (:results relaxed-report))]
        (is (= :context_drift (:status strict-item)))
        (is (= :rewrap_only (:reason strict-item)))
        (is (true? (:rewrap_only strict-item)))
        (is (true? (:failed strict-item)))
        (is (false? (:failed relaxed-item)))
        (is (result/ok? (schema/validate :citena/DriftReport strict-report)))))

    (testing "context_drift semantic edit"
      (let [report (drift/evaluate-drift [citation]
                                         {:strict? true
                                          :source-store (constantly semantic-doc)})
            item (first (:results report))]
        (is (= :context_drift (:status item)))
        (is (= :semantic_edit (:reason item)))
        (is (false? (:rewrap_only item)))
        (is (true? (:failed item)))))

    (testing "quote_drift carries unified diff and fails even when not strict"
      (let [report (drift/evaluate-drift [(assoc citation :pinned_container_text "First line of prose\nwith the pinned quote here.")]
                                         {:strict? false
                                          :source-store (constantly quote_changed-doc)})
            item (first (:results report))]
        (is (= :quote_drift (:status item)))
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
    (is (= :context_drift (:status item)))
    (is (= :semantic_edit (:reason item)))
    (is (false? (:rewrap_only item)))))

(deftest whole-file-and-sources-overlay-test
  (let [toml "[sec]\nval = 1\n"
        span {:exact "val = 1" :match_mode :raw_markdown}
        hashes (pin-anchor toml nil span)
        sources {"src-toml" {:witness {:witness_id "w-git"
                                       :kind :git_file
                                       :repo "https://example.org/r.git"
                                       :rev "abcdef1234567"
                                       :path "cfg.toml"}
                             :span span}}
        citation {:source_id "src-toml"
                  :hashes hashes}
        ambient-toml "[sec]\nval = 1\nother = 2\n"
        report (drift/evaluate-drift [citation]
                                     {:sources sources
                                      :source-store (fn [{:keys [source-id path]}]
                                                      (when (and (= source-id "src-toml") (= path "cfg.toml"))
                                                        ambient-toml))})
        item (first (:results report))]
    (is (= :ambient_update (:status item)))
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
        missing_file-report (drift/evaluate-drift [{:source_id "src-priv"
                                                    :container container
                                                    :span span
                                                    :hashes pinned}]
                                                  {:sources priv-sources
                                                   :source-store (constantly nil)})
        missing_container-report (drift/evaluate-drift [{:source_id "src-priv"
                                                         :container container
                                                         :span span
                                                         :hashes pinned}]
                                                       {:sources priv-sources
                                                        :check-mode :full
                                                        :source-store (constantly base-doc)})
        source_missing-report (drift/evaluate-drift [{:source_id "unknown-src"
                                                      :span span
                                                      :hashes pinned}]
                                                    {:sources priv-sources
                                                     :source-store (constantly base-doc)})
        invalid_anchor-report (drift/evaluate-drift [{:source_id "src-copy"
                                                      :container {:kind :line_range :start 1 :end 2}
                                                      :span span
                                                      :hashes pinned}]
                                                    {:sources priv-sources
                                                     :source-store (constantly base-doc)})
        missing_span-report (drift/evaluate-drift [{:source_id "src-copy"
                                                    :container {:kind :paragraph :heading_path ["guide"] :index 0}
                                                    :span {:exact "absent text" :match_mode :raw_markdown}
                                                    :hashes pinned}]
                                                  {:sources priv-sources
                                                   :check-mode :full
                                                   :source-store (constantly base-doc)})
        ambiguous_span-report (drift/evaluate-drift [{:source_id "src-copy"
                                                      :container {:kind :paragraph :heading_path ["guide"] :index 0}
                                                      :span {:exact "dup" :match_mode :raw_markdown}
                                                      :hashes pinned}]
                                                    {:sources priv-sources
                                                     :source-store (constantly "# Guide\n\ndup dup\n")})
        border_mismatch-report (drift/evaluate-drift [{:source_id "src-copy"
                                                       :container {:kind :paragraph :heading_path ["guide"] :index 0}
                                                       :span {:exact "pinned quote" :prefix "wrong " :match_mode :raw_markdown}
                                                       :hashes pinned}]
                                                     {:sources priv-sources
                                                      :check-mode :full
                                                      :source-store (constantly base-doc)})
        mf-item (first (:results missing_file-report))
        mc-item (first (:results missing_container-report))
        copy-item (first (:results missing_span-report))]
    (is (= :missing_file (:reason mf-item)))
    (is (= path-placeholder (:path mf-item)))
    (is (not (string/includes? (pr-str mf-item) "/secret/notes.md")))
    (is (result/ok? (schema/validate :citena/DriftReport missing_file-report)))
    (is (= :missing_container (:reason mc-item)))
    (is (not (string/includes? (pr-str mc-item) "secret-heading")))
    (is (not (string/includes? (pr-str mc-item) "/secret/notes.md")))
    (is (result/ok? (schema/validate :citena/DriftReport missing_container-report)))
    (is (= :source_missing (:reason (first (:results source_missing-report)))))
    (is (= :invalid_anchor (:reason (first (:results invalid_anchor-report)))))
    (is (= :missing_span (:reason copy-item)))
    (is (= excerpt-placeholder (get-in copy-item [:diff :diff])))
    (is (true? (:redacted copy-item)))
    (is (= :ambiguous_span (:reason (first (:results ambiguous_span-report)))))
    (is (= :border_mismatch (:reason (first (:results border_mismatch-report)))))))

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

(deftest unanchored-non-local-witness-classification-test
  (let [sources {"src-web" {:witness {:witness_id "w-web"
                                      :kind :web_doc
                                      :url "https://example.org/spec"}}
                 "src-cli" {:witness {:witness_id "w-cli"
                                      :kind :local_cli
                                      :command ["tool" "--help"]}}
                 "src-exp" {:witness {:witness_id "w-exp"
                                      :kind :experiment
                                      :experiment_id "exp-1"
                                      :observed_at "2026-04-01"}}
                 "src-bib" {:witness {:witness_id "w-bib"
                                      :kind :bibliographic
                                      :title "Design Handbook"}}
                 "src-git" {:witness {:witness_id "w-git"
                                      :kind :git_file
                                      :repo "https://example.org/repo.git"
                                      :rev "0123456789abcdef"
                                      :path "docs/guide.md"}}
                 "src-local" {:witness {:witness_id "w-local"
                                        :kind :local_file
                                        :path "notes/local.md"}}}
        unanchored-cits [{:citation_id "c-web" :source_id "src-web" :mode :cite}
                         {:citation_id "c-cli" :source_id "src-cli" :mode :cite}
                         {:citation_id "c-exp" :source_id "src-exp" :mode :cite}
                         {:citation_id "c-bib" :source_id "src-bib" :mode :cite}]]
    (testing "unanchored non-local witnesses classify as :unanchored with :failed false even under --strict"
      (let [report (drift/evaluate-drift unanchored-cits
                                         {:sources sources
                                          :strict? true
                                          :source-store nil})
            by-id (into {} (map (juxt :citation_id identity)) (:results report))]
        (is (result/ok? (schema/validate :citena/DriftReport report)))
        (is (= 4 (get-in report [:summary :total])))
        (is (= 4 (get-in report [:summary :unanchored])))
        (is (= 0 (get-in report [:summary :failed])))
        (is (= :unanchored (:status (get by-id "c-web"))))
        (is (= :no_local_snapshot (:reason (get by-id "c-web"))))
        (is (false? (:failed (get by-id "c-web"))))
        (is (= :unanchored (:status (get by-id "c-cli"))))
        (is (= :no_local_snapshot (:reason (get by-id "c-cli"))))
        (is (= :unanchored (:status (get by-id "c-exp"))))
        (is (= :no_local_snapshot (:reason (get by-id "c-exp"))))
        (is (= :unanchored (:status (get by-id "c-bib"))))
        (is (= :unanchored_witness (:reason (get by-id "c-bib"))))))

    (testing "opting :unanchored into :fail-on marks unanchored items as failed"
      (let [report (drift/evaluate-drift unanchored-cits
                                         {:sources sources
                                          :strict? false
                                          :fail-on [:quote_drift :unanchored]
                                          :source-store nil})]
        (is (= 4 (get-in report [:summary :unanchored])))
        (is (= 4 (get-in report [:summary :failed])))
        (is (every? :failed (:results report)))
        (is (result/ok? (schema/validate :citena/DriftReport report)))))

    (testing "missing git_file, local_file, and anchored web_doc citations still fail as quote_drift / missing_file"
      (let [span {:exact "pinned quote" :match_mode :raw_markdown}
            hashes (pin-anchor base-doc nil span)
            anchored-cits [{:citation_id "c-git" :source_id "src-git" :span span :hashes hashes}
                           {:citation_id "c-local" :source_id "src-local" :span span :hashes hashes}
                           {:citation_id "c-web-anchored" :source_id "src-web" :path "snap.md" :span span :hashes hashes}]
            report (drift/evaluate-drift anchored-cits
                                         {:sources sources
                                          :strict? false
                                          :source-store nil})]
        (is (= 3 (get-in report [:summary :quote_drift])))
        (is (= 0 (get-in report [:summary :unanchored])))
        (is (= 3 (get-in report [:summary :failed])))
        (is (every? #(and (= :quote_drift (:status %))
                          (= :missing_file (:reason %))
                          (true? (:failed %)))
                    (:results report)))))))

(deftest offline-web-and-cli-snapshot-drift-test
  (let [container {:kind :paragraph :heading_path ["guide"] :index 0}
        span {:exact "pinned quote" :match_mode :raw_markdown}
        pinned (pin-anchor base-doc container span)
        base-sha (hash/sha256-string base-doc)
        churned-doc (str "<!-- Updated 2m ago -->\n\n" base-doc "\nFooter cookie banner.\n")
        context-doc (string/replace base-doc "First line of prose" "Revised intro line")
        quote-doc (string/replace base-doc "pinned quote" "altered quote")
        cli-stdout "feature_a  beta   enabled\nfeature_b  stable disabled\n"
        cli-sha (hash/sha256-string cli-stdout)
        cli-churned (str "header banner\n" cli-stdout)
        cli-span {:exact "feature_a  beta" :match_mode :raw_markdown}
        cli-hashes (pin-anchor cli-stdout nil cli-span)
        sources {"web-anchored" {:path "snapshots/guide.md"
                                 :snapshot {:sha256 base-sha}
                                 :witness {:witness_id "w-web-1"
                                           :kind :web_doc
                                           :url "https://example.org/guide"
                                           :etag "\"v1\""
                                           :last_modified "Tue, 01 Apr 2026 12:00:00 GMT"}}
                 "web-snap-only" {:path "snapshots/guide.md"
                                  :snapshot {:sha256 base-sha}
                                  :witness {:witness_id "w-web-2"
                                            :kind :web_doc
                                            :url "https://example.org/guide"}}
                 "web-no-digest" {:path "snapshots/guide.md"
                                  :witness {:witness_id "w-web-3"
                                            :kind :web_doc
                                            :url "https://example.org/guide"}}
                 "cli-anchored" {:path "snapshots/cli.txt"
                                 :snapshot {:sha256 cli-sha}
                                 :witness {:witness_id "w-cli-1"
                                           :kind :local_cli
                                           :command ["tool" "features" "list"]}}
                 "cli-snap-only" {:path "snapshots/cli.txt"
                                  :snapshot {:sha256 cli-sha}
                                  :witness {:witness_id "w-cli-2"
                                            :kind :local_cli
                                            :command ["tool" "features" "list"]}}
                 "web-private" {:path "private/internal-doc.md"
                                :snapshot {:sha256 base-sha}
                                :witness {:witness_id "w-web-priv"
                                          :kind :web_doc
                                          :url "https://internal.example/doc"
                                          :private true}}}
        anchored-web-cit {:source_id "web-anchored" :container container :span span :hashes pinned}
        anchored-cli-cit {:source_id "cli-anchored" :span cli-span :hashes cli-hashes}]

    (testing "anchored mounted web_doc snapshot evaluates 4-state drift with ambient_update on outer chrome churn"
      (let [border-span {:start "with the " :end " here." :match_mode :raw_markdown}
            border-pinned (pin-anchor base-doc container border-span)
            border-cit {:source_id "web-anchored" :container container :span border-span :hashes border-pinned}
            fresh (drift/evaluate-drift [anchored-web-cit]
                                        {:sources sources :strict? true :source-store (constantly base-doc)})
            ambient (drift/evaluate-drift [anchored-web-cit]
                                          {:sources sources :strict? true :source-store (constantly churned-doc)})
            ambient-fail (drift/evaluate-drift [anchored-web-cit]
                                               {:sources sources
                                                :fail-on [:quote_drift :ambient_update]
                                                :source-store (constantly churned-doc)})
            ctx (drift/evaluate-drift [anchored-web-cit]
                                      {:sources sources :strict? true :source-store (constantly context-doc)})
            quote-d (drift/evaluate-drift [anchored-web-cit]
                                          {:sources sources :strict? false :source-store (constantly quote-doc)})
            border-quote-d (drift/evaluate-drift [border-cit]
                                                 {:sources sources :strict? false :source-store (constantly quote-doc)})]
        (is (= :fresh (get-in fresh [:results 0 :status])))
        (is (= :unchanged (get-in fresh [:results 0 :reason])))
        (is (false? (get-in fresh [:results 0 :failed])))
        (is (= :ambient_update (get-in ambient [:results 0 :status])))
        (is (= :ambient_edit (get-in ambient [:results 0 :reason])))
        (is (false? (get-in ambient [:results 0 :failed])))
        (is (= :ambient_update (get-in ambient-fail [:results 0 :status])))
        (is (true? (get-in ambient-fail [:results 0 :failed])))
        (is (= :context_drift (get-in ctx [:results 0 :status])))
        (is (= :semantic_edit (get-in ctx [:results 0 :reason])))
        (is (true? (get-in ctx [:results 0 :failed])))
        (is (= :quote_drift (get-in quote-d [:results 0 :status])))
        (is (= :missing_span (get-in quote-d [:results 0 :reason])))
        (is (true? (get-in quote-d [:results 0 :failed])))
        (is (= :quote_drift (get-in border-quote-d [:results 0 :status])))
        (is (= :quote_changed (get-in border-quote-d [:results 0 :reason])))
        (is (true? (get-in border-quote-d [:results 0 :failed])))))

    (testing "anchored mounted snapshot folds witness.snapshot_sha256 into Level 1 file-match?"
      (let [pinned-to-churned (pin-anchor churned-doc container span)
            cit {:source_id "web-anchored" :container container :span span :hashes pinned-to-churned}
            report (drift/evaluate-drift [cit]
                                         {:sources sources :strict? true :source-store (constantly churned-doc)})]
        ;; hashes.file_sha256 matches churned-doc, but witness.snapshot_sha256 holds base-sha -> ambient_update
        (is (= :ambient_update (get-in report [:results 0 :status])))
        (is (= :ambient_edit (get-in report [:results 0 :reason])))
        (is (false? (get-in report [:results 0 :failed])))))

    (testing "anchored mounted local_cli whole-file snapshot preserves ambient_update on unrelated output lines"
      (let [fresh (drift/evaluate-drift [anchored-cli-cit]
                                        {:sources sources :strict? true :source-store (constantly cli-stdout)})
            ambient (drift/evaluate-drift [anchored-cli-cit]
                                          {:sources sources :strict? true :source-store (constantly cli-churned)})]
        (is (= :fresh (get-in fresh [:results 0 :status])))
        (is (= :ambient_update (get-in ambient [:results 0 :status])))
        (is (= :ambient_edit (get-in ambient [:results 0 :reason])))
        (is (false? (get-in ambient [:results 0 :failed])))))

    (testing "unanchored snapshot-only witnesses verify raw bytes against snapshot_sha256"
      (let [web-ok (drift/evaluate-drift [{:source_id "web-snap-only" :mode :cite}]
                                         {:sources sources :strict? true :source-store (constantly base-doc)})
            web-bad (drift/evaluate-drift [{:source_id "web-snap-only" :mode :cite}]
                                          {:sources sources :strict? false :source-store (constantly churned-doc)})
            cli-ok (drift/evaluate-drift [{:source_id "cli-snap-only" :mode :cite}]
                                         {:sources sources :strict? true :source-store (constantly cli-stdout)})
            cli-bad (drift/evaluate-drift [{:source_id "cli-snap-only" :mode :cite}]
                                          {:sources sources :strict? false :source-store (constantly cli-churned)})]
        (is (= :fresh (get-in web-ok [:results 0 :status])))
        (is (= :unchanged (get-in web-ok [:results 0 :reason])))
        (is (false? (get-in web-ok [:results 0 :failed])))
        (is (= :quote_drift (get-in web-bad [:results 0 :status])))
        (is (= :snapshot_mismatch (get-in web-bad [:results 0 :reason])))
        (is (true? (get-in web-bad [:results 0 :failed])))
        (is (= :fresh (get-in cli-ok [:results 0 :status])))
        (is (= :quote_drift (get-in cli-bad [:results 0 :status])))
        (is (= :snapshot_mismatch (get-in cli-bad [:results 0 :reason])))
        (is (true? (get-in cli-bad [:results 0 :failed])))
        (is (result/ok? (schema/validate :citena/DriftReport web-bad)))))

    (testing "mounted snapshot with neither snapshot_sha256 nor anchor hashes stays :unanchored"
      (let [report (drift/evaluate-drift [{:source_id "web-no-digest" :mode :cite}]
                                         {:sources sources :strict? true :source-store (constantly base-doc)})]
        (is (= :unanchored (get-in report [:results 0 :status])))
        (is (= :unanchored_witness (get-in report [:results 0 :reason])))
        (is (false? (get-in report [:results 0 :failed])))))

    (testing "malformed partial anchors fail deterministically as quote_drift / invalid_anchor"
      (doseq [partial-cit [{:source_id "web-snap-only" :container container}
                           {:source_id "web-snap-only" :span span}
                           {:source_id "web-snap-only" :hashes pinned}
                           {:source_id "web-snap-only" :container container :span span}]]
        (let [mounted (drift/evaluate-drift [partial-cit]
                                            {:sources sources :source-store (constantly base-doc)})
              unmounted (drift/evaluate-drift [partial-cit]
                                              {:sources sources :source-store nil})]
          (is (= :quote_drift (get-in mounted [:results 0 :status])) (pr-str partial-cit))
          (is (= :invalid_anchor (get-in mounted [:results 0 :reason])) (pr-str partial-cit))
          (is (= :quote_drift (get-in unmounted [:results 0 :status])) (pr-str partial-cit))
          (is (= :invalid_anchor (get-in unmounted [:results 0 :reason])) (pr-str partial-cit)))))

    (testing "private web_doc snapshot redacts :path in drift items on mismatch and when unanchored"
      (let [path-placeholder (:redacted_path_placeholder (defaults/section :privacy))
            mismatch (drift/evaluate-drift [{:source_id "web-private" :mode :cite}]
                                           {:sources sources :source-store (constantly churned-doc)})
            unmounted (drift/evaluate-drift [{:source_id "web-private" :mode :cite}]
                                            {:sources sources :source-store nil})]
        (is (= path-placeholder (get-in mismatch [:results 0 :path])))
        (is (true? (get-in mismatch [:results 0 :redacted])))
        (is (not (string/includes? (pr-str mismatch) "private/internal-doc.md")))
        (is (= path-placeholder (get-in unmounted [:results 0 :path])))
        (is (true? (get-in unmounted [:results 0 :redacted])))
        (is (not (string/includes? (pr-str unmounted) "private/internal-doc.md")))))))

(defspec anchored-truth-table-and-unanchored-fail-on-properties 50
  (prop/for-all [f gen/boolean
                 ce gen/boolean
                 cn gen/boolean
                 q gen/boolean
                 strict? gen/boolean
                 non-local-kind (gen/elements [:web_doc :local_cli :experiment :bibliographic])
                 fail-on-unanchored? gen/boolean]
                (let [{:keys [status]} (drift/classify-hashes f ce cn q)
                      w (case non-local-kind
                          :web_doc {:witness_id "w" :kind :web_doc :url "https://example.org/p"}
                          :local_cli {:witness_id "w" :kind :local_cli :command ["true"]}
                          :experiment {:witness_id "w" :kind :experiment :experiment_id "e1" :observed_at "2026-04-01"}
                          :bibliographic {:witness_id "w" :kind :bibliographic :title "Book"})
                      fail-on (if fail-on-unanchored? [:quote_drift :unanchored] [:quote_drift])
                      rep (drift/evaluate-drift [{:source_id "s" :mode :cite}]
                                                {:sources {"s" {:witness w}}
                                                 :strict? strict?
                                                 :fail-on fail-on
                                                 :source-store nil})
                      item (first (:results rep))]
                  (and (contains? #{:fresh :ambient_update :context_drift :quote_drift} status)
                       (= :unanchored (:status item))
                       (= fail-on-unanchored? (:failed item))
                       (result/ok? (schema/validate :citena/DriftReport rep))))))

(deftest local-cli-output-scope-drift-test
  (let [features-orig (str "feature      stage   enabled\n"
                           "shell_tool   beta    false\n"
                           "hooks_v2     stable  true\n")
        features-unselected-changed (str "feature      stage   enabled\n"
                                         "shell_tool   beta    true\n"
                                         "hooks_v2     stable  false\n")
        features-selected-changed (str "feature      stage   enabled\n"
                                       "shell_tool   stable  false\n"
                                       "hooks_v2     stable  true\n")
        cols-scope {:kind :columns
                    :delimiter :whitespace
                    :header_row true
                    :columns ["feature" "stage"]}
        row-scope {:kind :columns
                   :delimiter :whitespace
                   :header_row true
                   :columns ["feature" "stage"]
                   :key_column "feature"
                   :row_key "shell_tool"}
        span {:exact "shell_tool beta" :match_mode :raw_markdown}
        pinned-cols (:hashes (:value (anchor/resolve-anchor features-orig {:output_scope cols-scope :span span})))
        pinned-row (:hashes (:value (anchor/resolve-anchor features-orig {:output_scope row-scope})))
        json-orig "{\"meta\":{\"ts\":1},\"capabilities\":{\"hooks\":{\"v2\":true,\"v1\":false}}}"
        json-reordered "{\"capabilities\":{\"hooks\":{\"v1\":false,\"v2\":true}},\"meta\":{\"ts\":999}}"
        json-drifted "{\"capabilities\":{\"hooks\":{\"v1\":false,\"v2\":false}},\"meta\":{\"ts\":999}}"
        ptr-container {:kind :json_pointer :pointer "/capabilities/hooks"}
        json-span {:exact "{\"v1\":false,\"v2\":true}" :match_mode :raw_markdown}
        pinned-json (:hashes (:value (anchor/resolve-anchor json-orig {:container ptr-container :span json-span})))
        sources {"cli-features" {:path "snapshots/features.txt"
                                 :output_scope cols-scope
                                 :snapshot {:sha256 (hash/sha256-string features-orig)}
                                 :witness {:witness_id "w-cli-feat"
                                           :kind :local_cli
                                           :command ["codex" "features" "list"]}}
                 "cli-json" {:path "snapshots/info.json"
                             :container ptr-container
                             :span json-span
                             :witness {:witness_id "w-cli-json"
                                       :kind :local_cli
                                       :command ["tool" "info" "--json"]}}
                 "cli-private" {:path "private/secret-cli.txt"
                                :output_scope row-scope
                                :witness {:witness_id "w-cli-priv"
                                          :kind :local_cli
                                          :command ["secret-tool" "dump"]
                                          :private true}}}]

    (testing "flipping unselected column classifies as ambient_update (exit 0) while changing selected column triggers quote_drift with scoped diff"
      (let [cit {:source_id "cli-features" :mode :cite :span span :hashes pinned-cols}
            fresh (drift/evaluate-drift [cit] {:sources sources :strict? true :source-store (constantly features-orig)})
            ambient (drift/evaluate-drift [cit] {:sources sources :strict? true :source-store (constantly features-unselected-changed)})
            drifted (drift/evaluate-drift [cit] {:sources sources :strict? false :source-store (constantly features-selected-changed)})]
        (is (= :fresh (get-in fresh [:results 0 :status])))
        (is (= :ambient_update (get-in ambient [:results 0 :status])))
        (is (= :ambient_edit (get-in ambient [:results 0 :reason])))
        (is (false? (get-in ambient [:results 0 :failed])))
        (is (= :quote_drift (get-in drifted [:results 0 :status])))
        (is (= :missing_span (get-in drifted [:results 0 :reason])))
        (is (true? (get-in drifted [:results 0 :failed])))
        ;; Diff compares scoped projection (no host-local `enabled` column values).
        (is (= "shell_tool stable\nhooks_v2 stable" (get-in drifted [:results 0 :diff :actual])))
        (is (not (string/includes? (get-in drifted [:results 0 :diff :diff]) "false")))
        (is (result/ok? (schema/validate :citena/DriftReport drifted)))))

    (testing "citation-level output_scope overrides witness output_scope and whole-projection hashes work without span"
      (let [cit {:source_id "cli-features"
                 :mode :cite
                 :output_scope row-scope
                 :pinned_text "shell_tool beta"
                 :hashes pinned-row}
            ambient (drift/evaluate-drift [cit] {:sources sources :strict? true :source-store (constantly features-unselected-changed)})
            drifted (drift/evaluate-drift [cit] {:sources sources :strict? true :source-store (constantly features-selected-changed)})]
        (is (= :ambient_update (get-in ambient [:results 0 :status])))
        (is (false? (get-in ambient [:results 0 :failed])))
        (is (= :quote_drift (get-in drifted [:results 0 :status])))
        (is (= :quote_changed (get-in drifted [:results 0 :reason])))
        (is (= "shell_tool stable" (get-in drifted [:results 0 :diff :actual])))))

    (testing "json_pointer container + RFC 8785 JCS isolates key reordering and unrelated JSON fields as ambient_update"
      (let [cit {:source_id "cli-json" :mode :cite :hashes pinned-json}
            ambient (drift/evaluate-drift [cit] {:sources sources :strict? true :source-store (constantly json-reordered)})
            drifted (drift/evaluate-drift [cit] {:sources sources :strict? true :source-store (constantly json-drifted)})
            bad-ptr (drift/evaluate-drift [(assoc cit :container {:kind :json_pointer :pointer "/missing"})]
                                          {:sources sources :strict? true :check-mode :full :source-store (constantly json-orig)})]
        (is (= :ambient_update (get-in ambient [:results 0 :status])))
        (is (false? (get-in ambient [:results 0 :failed])))
        (is (= :quote_drift (get-in drifted [:results 0 :status])))
        (is (= :missing_span (get-in drifted [:results 0 :reason])))
        (is (= "{\"v1\":false,\"v2\":false}" (get-in drifted [:results 0 :diff :actual])))
        (is (= :quote_drift (get-in bad-ptr [:results 0 :status])))
        (is (= :missing_container (get-in bad-ptr [:results 0 :reason])))))

    (testing "private local_cli witness redacts scoped diffs and paths"
      (let [excerpt-placeholder (:redacted_excerpt_placeholder (defaults/section :privacy))
            path-placeholder (:redacted_path_placeholder (defaults/section :privacy))
            cit {:source_id "cli-private" :mode :cite :pinned_text "shell_tool beta" :hashes pinned-row}
            drifted (drift/evaluate-drift [cit] {:sources sources :source-store (constantly features-selected-changed)})
            item (get-in drifted [:results 0])]
        (is (= :quote_drift (:status item)))
        (is (= path-placeholder (:path item)))
        (is (= excerpt-placeholder (get-in item [:diff :actual])))
        (is (true? (:redacted item)))
        (is (not (string/includes? (pr-str drifted) "shell_tool stable")))
        (is (not (string/includes? (pr-str drifted) "private/secret-cli.txt")))))))

(deftest html-element-four-state-drift-test
  (let [html-orig (str "<!doctype html><html><head><meta name=\"csrf-token\" content=\"abc\"></head>"
                       "<body><nav>Nav 1</nav>"
                       "<article id=\"spec\">"
                       "<div class=\"copy-button\">Copy</div>"
                       "<p class=\"css-1\">Lead visible prose stays here.</p>"
                       "<p class=\"css-2\">Pinned quote line one.</p>"
                       "<p class=\"css-3\">Pinned quote line two.</p>"
                       "<time class=\"last-updated\">Updated 1m ago</time>"
                       "</article><footer>Footer 1</footer></body></html>")
        html-ambient (str "<!doctype html><html><head><meta name=\"csrf-token\" content=\"xyz\">"
                          "<script>analytics('v2')</script></head>"
                          "<body><nav>Nav 2</nav>"
                          "<article id=\"spec\" data-rev=\"9\">"
                          "<!-- new comment -->"
                          "<style>.a{color:blue}</style>"
                          "<div class=\"copy-button\">Copied!</div>"
                          "<section class=\"wrap-a\"><p class=\"css-999\"><span>Lead visible prose</span> stays here.</p></section>"
                          "<div class=\"wrap-b\"><p>Pinned quote line one.</p><p>Pinned quote line two.</p></div>"
                          "<time class=\"last-updated\">Updated 99m ago</time>"
                          "<template><p>Ignored template</p></template>"
                          "</article><footer>Footer 99</footer></body></html>")
        html-rewrap (string/replace html-orig "Lead visible prose stays here." "Lead visible\nprose   stays here.")
        html-semantic (string/replace html-orig "Lead visible prose stays here." "Lead visible prose was edited.")
        html-quote-mutated (string/replace html-orig "Pinned quote line two." "Pinned quote line CHANGED.")
        container {:kind :html_element
                   :selector "article#spec"
                   :exclude [".copy-button" ".last-updated" "time"]}
        span {:exact "Pinned quote line one.\n\nPinned quote line two."
              :match_mode :rendered_text}
        pinned-hashes (:hashes (:value (anchor/resolve-anchor html-orig {:container container :span span})))
        sources {"web-spec" {:path "snapshots/spec.html"
                             :container container
                             :span span
                             :hashes pinned-hashes
                             :snapshot {:sha256 (:file_sha256 pinned-hashes)}
                             :witness {:witness_id "w-web-spec"
                                       :kind :web_doc
                                       :url "https://example.org/spec"}}}
        cit {:source_id "web-spec" :mode :cite}]
    (testing "outer chrome, class rotation, wrapper refactors, scripts/comments, and excluded widget mutations classify as ambient_update (exit 0 even under --strict)"
      (let [rep (drift/evaluate-drift [cit] {:sources sources :strict? true :source-store (constantly html-ambient)})
            item (get-in rep [:results 0])]
        (is (= :ambient_update (:status item)))
        (is (= :ambient_edit (:reason item)))
        (is (false? (:failed item)))
        (is (result/ok? (schema/validate :citena/DriftReport rep)))))

    (testing "rewrapping visible prose inside selector classifies as context_drift (:rewrap_only)"
      (let [rep (drift/evaluate-drift [cit] {:sources sources :strict? true :source-store (constantly html-rewrap)})
            item (get-in rep [:results 0])]
        (is (= :context_drift (:status item)))
        (is (= :rewrap_only (:reason item)))
        (is (true? (:rewrap_only item)))
        (is (true? (:failed item)))))

    (testing "editing non-cited visible prose inside selector classifies as context_drift (:semantic_edit)"
      (let [rep (drift/evaluate-drift [cit] {:sources sources :strict? true :source-store (constantly html-semantic)})
            item (get-in rep [:results 0])]
        (is (= :context_drift (:status item)))
        (is (= :semantic_edit (:reason item)))
        (is (false? (:rewrap_only item)))))

    (testing "editing cited span triggers quote_drift with stripped plain-text unified diff (zero raw HTML tags)"
      (let [rep (drift/evaluate-drift [cit] {:sources sources :strict? false :source-store (constantly html-quote-mutated)})
            item (get-in rep [:results 0])]
        (is (= :quote_drift (:status item)))
        (is (= :missing_span (:reason item)))
        (is (true? (:failed item)))
        (is (string/includes? (get-in item [:diff :actual]) "Pinned quote line CHANGED."))
        (is (not (string/includes? (get-in item [:diff :actual]) "<article")))
        (is (not (string/includes? (get-in item [:diff :actual]) "copy-button")))))))

(defn- counting-markdown-parser
  [parse-count-atom]
  (let [delegate (commonmark/parser)]
    (reify
      parser/ContentParser
      (list-containers [_ raw-bytes opts]
        (swap! parse-count-atom inc)
        (parser/list-containers delegate raw-bytes opts))
      (extract-container [_ raw-bytes selector opts]
        (swap! parse-count-atom inc)
        (parser/extract-container delegate raw-bytes selector opts))
      (render-plain-text [_ raw-bytes selector opts]
        (swap! parse-count-atom inc)
        (parser/render-plain-text delegate raw-bytes selector opts))
      parser/CachedContentParser
      (parse-document [_ raw-bytes opts]
        (swap! parse-count-atom inc)
        (parser/parse-document delegate raw-bytes opts))
      (extract-container-from-doc [_ parsed-doc selector opts]
        (parser/extract-container-from-doc delegate parsed-doc selector opts))
      (render-plain-text-from-doc [_ parsed-doc selector opts]
        (parser/render-plain-text-from-doc delegate parsed-doc selector opts)))))

(deftest fifty-citation-parse-once-cache-and-layered-short-circuit-test
  (let [md-doc (str "# Spec\n\n"
                    (string/join " " (map #(str "clause-" % " holds.") (range 50)))
                    "\n\n## Footer\n\nInitial footer.\n")
        md-outer-churn (string/replace md-doc "Initial footer." "Updated footer v2.")
        md-container {:kind :paragraph :heading_path ["spec"] :index 0}
        md-cits (mapv (fn [i]
                        (let [span {:exact (str "clause-" i " holds.") :match_mode :raw_markdown}]
                          {:citation_id (str "md-" i)
                           :source_id "src-md"
                           :path "docs/spec.md"
                           :container md-container
                           :span span
                           :hashes (pin-anchor md-doc md-container span)}))
                      (range 50))
        html-doc (str "<!doctype html><html><body><header>Date: 2026-01-01</header>"
                      "<article id=\"spec\"><div class=\"copy-button\">Copy</div><p>"
                      (string/join " " (map #(str "rule-" % " ok.") (range 50)))
                      "</p><time>1m ago</time></article></body></html>")
        html-outer-churn (-> html-doc
                             (string/replace "Date: 2026-01-01" "Date: 2026-12-20")
                             (string/replace "1m ago" "99m ago"))
        html-container {:kind :html_element
                        :selector "article#spec"
                        :exclude [".copy-button" "time"]}
        html-cits (mapv (fn [i]
                          (let [span {:exact (str "rule-" i " ok.") :match_mode :rendered_text}]
                            {:citation_id (str "html-" i)
                             :source_id "src-html"
                             :path "snapshots/spec.html"
                             :container html-container
                             :span span
                             :hashes (pin-anchor html-doc html-container span)}))
                        (range 50))]

    (testing "50 Markdown citations at Level 1: 1 read, 0 parses, 50 file short-circuits, truthful partial observed_hashes"
      (let [reads (atom 0)
            parses (atom 0)
            report (drift/evaluate-drift md-cits
                                         {:parsers {:markdown (counting-markdown-parser parses)}
                                          :source-store (fn [_]
                                                          (swap! reads inc)
                                                          md-doc)})]
        (is (= 1 @reads))
        (is (= 0 @parses))
        (is (= {:sources_loaded 1
                :files_parsed 0
                :containers_evaluated 0
                :short_circuited_file 50
                :short_circuited_container 0
                :full_span_evaluations 0}
               (:stats report)))
        (is (every? #(and (= :fresh (:status %))
                          (= :file (:evaluated_to %))
                          (true? (:short_circuited %))
                          (= #{:file_sha256} (set (keys (:observed_hashes %)))))
                    (:results report)))
        (is (result/ok? (schema/validate :citena/DriftReport report)))))

    (testing "50 Markdown citations at Level 2: 1 read, 1 parse, 1 container eval, 50 container short-circuits"
      (let [reads (atom 0)
            parses (atom 0)
            report (drift/evaluate-drift md-cits
                                         {:parsers {:markdown (counting-markdown-parser parses)}
                                          :source-store (fn [_]
                                                          (swap! reads inc)
                                                          md-outer-churn)})]
        (is (= 1 @reads))
        (is (= 1 @parses))
        (is (= {:sources_loaded 1
                :files_parsed 1
                :containers_evaluated 1
                :short_circuited_file 0
                :short_circuited_container 50
                :full_span_evaluations 0}
               (:stats report)))
        (is (every? #(and (= :ambient_update (:status %))
                          (= :container (:evaluated_to %))
                          (true? (:short_circuited %))
                          (= #{:file_sha256 :container_exact_sha256}
                             (set (keys (:observed_hashes %)))))
                    (:results report)))
        (is (result/ok? (schema/validate :citena/DriftReport report)))))

    (testing "50 HTML citations at Level 1 and Level 2"
      (let [reads-l1 (atom 0)
            rep-l1 (drift/evaluate-drift html-cits
                                         {:source-store (fn [_]
                                                          (swap! reads-l1 inc)
                                                          html-doc)})
            reads-l2 (atom 0)
            rep-l2 (drift/evaluate-drift html-cits
                                         {:source-store (fn [_]
                                                          (swap! reads-l2 inc)
                                                          html-outer-churn)})]
        (is (= 1 @reads-l1))
        (is (= {:sources_loaded 1
                :files_parsed 0
                :containers_evaluated 0
                :short_circuited_file 50
                :short_circuited_container 0
                :full_span_evaluations 0}
               (:stats rep-l1)))
        (is (= 1 @reads-l2))
        (is (= {:sources_loaded 1
                :files_parsed 1
                :containers_evaluated 1
                :short_circuited_file 0
                :short_circuited_container 50
                :full_span_evaluations 0}
               (:stats rep-l2)))
        (is (every? #(= :ambient_update (:status %)) (:results rep-l2)))))

    (testing "--full-audit (:full) retains parse-once cache while catching hand-corrupted hashes"
      (let [reads (atom 0)
            parses (atom 0)
            corrupted-cits (-> md-cits
                               (assoc-in [0 :hashes :quote_sha256]
                                         (str "sha256:" (apply str (repeat 64 "0"))))
                               (assoc-in [1 :hashes :container_norm_sha256]
                                         (str "sha256:" (apply str (repeat 64 "f")))))
            layered-rep (drift/evaluate-drift corrupted-cits
                                              {:parsers {:markdown (counting-markdown-parser (atom 0))}
                                               :source-store (constantly md-doc)})
            full-rep (drift/evaluate-drift corrupted-cits
                                           {:full-audit true
                                            :strict? true
                                            :parsers {:markdown (counting-markdown-parser parses)}
                                            :source-store (fn [_]
                                                            (swap! reads inc)
                                                            md-doc)})]
        (is (= 50 (get-in layered-rep [:stats :short_circuited_file])))
        (is (= 1 @reads))
        (is (= 1 @parses))
        (is (= {:sources_loaded 1
                :files_parsed 1
                :containers_evaluated 1
                :short_circuited_file 0
                :short_circuited_container 0
                :full_span_evaluations 50}
               (:stats full-rep)))
        (is (= :quote_drift (get-in full-rep [:results 0 :status])))
        (is (= :quote_changed (get-in full-rep [:results 0 :reason])))
        (is (= :context_drift (get-in full-rep [:results 1 :status])))
        (is (= :semantic_edit (get-in full-rep [:results 1 :reason])))
        (is (= 48 (get-in full-rep [:summary :fresh])))
        (is (every? #(and (= :span (:evaluated_to %))
                          (false? (:short_circuited %)))
                    (:results full-rep)))))))

(deftest layered-short-circuit-soundness-guards-test
  (testing "never short-circuits Level 2 on prose rewrap (container_exact mismatch even when container_norm matches)"
    (let [container {:kind :paragraph :heading_path ["guide"] :index 0}
          span {:exact "line of prose\nwith the pinned" :match_mode :raw_markdown}
          pinned (pin-anchor base-doc container span)
          cit {:source_id "src-doc"
               :path "docs/guide.md"
               :container container
               :span span
               :hashes pinned}
          rewrapped (string/replace base-doc
                                    "First line of prose\nwith the pinned quote here."
                                    "First line of prose with the pinned quote here.")
          rep (drift/evaluate-drift [cit] {:source-store (constantly rewrapped)})
          item (first (:results rep))]
      (is (= :quote_drift (:status item)))
      (is (= :missing_span (:reason item)))
      (is (= :span (:evaluated_to item)))
      (is (false? (:short_circuited item)))
      (is (= 0 (get-in rep [:stats :short_circuited_container])))
      (is (= 1 (get-in rep [:stats :full_span_evaluations])))))

  (testing "never short-circuits Level 2 for Markdown match_mode: rendered_text when outer link-ref changes rendered text"
    (let [doc-v1 "# Guide\n\nSee [the spec][ref] for details.\n"
          doc-v2 "# Guide\n\nSee [the spec][ref] for details.\n\n[ref]: https://example.org/spec\n"
          container {:kind :paragraph :heading_path ["guide"] :index 0}
          span {:exact "[the spec][ref]" :match_mode :rendered_text}
          pinned (pin-anchor doc-v1 container span)
          cit {:source_id "src-md"
               :path "docs/guide.md"
               :container container
               :span span
               :hashes pinned}
          rep (drift/evaluate-drift [cit] {:source-store (constantly doc-v2)})
          item (first (:results rep))]
      ;; Container raw bytes are identical across doc-v1 and doc-v2, yet rendered_text changed!
      (is (= :quote_drift (:status item)))
      (is (= :missing_span (:reason item)))
      (is (= :span (:evaluated_to item)))
      (is (false? (:short_circuited item)))
      (is (= 0 (get-in rep [:stats :short_circuited_container])))
      (is (= 1 (get-in rep [:stats :full_span_evaluations])))))

  (testing "never short-circuits Level 1 when witness.snapshot_sha256 disagrees with observed_file_sha"
    (let [container {:kind :paragraph :heading_path ["guide"] :index 0}
          span {:exact "pinned quote" :match_mode :raw_markdown}
          pinned (pin-anchor base-doc container span)
          sources {"web-1" {:path "snap.md"
                            :snapshot {:sha256 (str "sha256:" (apply str (repeat 64 "a")))}
                            :witness {:witness_id "w-1"
                                      :kind :web_doc
                                      :url "https://example.org/doc"}}}
          cit {:source_id "web-1" :container container :span span :hashes pinned}
          rep (drift/evaluate-drift [cit] {:sources sources :source-store (constantly base-doc)})
          item (first (:results rep))]
      (is (= :ambient_update (:status item)))
      (is (= :container (:evaluated_to item)))
      (is (true? (:short_circuited item)))
      (is (= 0 (get-in rep [:stats :short_circuited_file])))
      (is (= 1 (get-in rep [:stats :short_circuited_container])))))

  (testing "pre-short-circuit guards reject invalid UTF-8, invalid match_mode, html+raw_markdown, and incomplete container hashes even when file_sha256 matches"
    (let [bad-utf8 (byte-array [(unchecked-byte 0xFF) (unchecked-byte 0xFE)])
          bad-utf8-sha (hash/sha256-bytes bad-utf8)
          bad-utf8-cit {:source_id "s"
                        :span {:exact "x" :match_mode :raw_markdown}
                        :hashes {:file_sha256 bad-utf8-sha :quote_sha256 bad-utf8-sha}}
          html-raw-cit {:source_id "s"
                        :container {:kind :html_element :selector "p"}
                        :span {:exact "x" :match_mode :raw_markdown}
                        :hashes (pin-anchor base-doc {:kind :paragraph :heading_path ["guide"] :index 0}
                                            {:exact "pinned quote" :match_mode :raw_markdown})}
          incomplete-hash-cit {:source_id "s"
                               :container {:kind :paragraph :heading_path ["guide"] :index 0}
                               :span {:exact "pinned quote" :match_mode :raw_markdown}
                               :hashes (dissoc (pin-anchor base-doc {:kind :paragraph :heading_path ["guide"] :index 0}
                                                           {:exact "pinned quote" :match_mode :raw_markdown})
                                               :container_norm_sha256)}
          rep-utf8 (drift/evaluate-drift [bad-utf8-cit] {:source-store (constantly bad-utf8)})
          rep-html-raw (drift/evaluate-drift [html-raw-cit] {:source-store (constantly base-doc)})
          rep-incomplete (drift/evaluate-drift [incomplete-hash-cit] {:source-store (constantly base-doc)})]
      (is (= :quote_drift (get-in rep-utf8 [:results 0 :status])))
      (is (= :missing_file (get-in rep-utf8 [:results 0 :reason])))
      (is (= :none (get-in rep-utf8 [:results 0 :evaluated_to])))
      (is (false? (get-in rep-utf8 [:results 0 :short_circuited])))
      (is (= :quote_drift (get-in rep-html-raw [:results 0 :status])))
      (is (= :invalid_anchor (get-in rep-html-raw [:results 0 :reason])))
      (is (= :none (get-in rep-html-raw [:results 0 :evaluated_to])))
      (is (= :quote_drift (get-in rep-incomplete [:results 0 :status])))
      (is (= :invalid_anchor (get-in rep-incomplete [:results 0 :reason])))
      (is (= :none (get-in rep-incomplete [:results 0 :evaluated_to])))))

  (testing "pre-short-circuit guards reject malformed output_scope and malformed span optional fields even when file_sha256 matches"
    (let [file-sha (hash/sha256-string base-doc)
          base-hashes {:file_sha256 file-sha :quote_sha256 file-sha}
          bad-scope-kind {:source_id "s"
                          :output_scope {:kind :bogus}
                          :hashes base-hashes}
          bad-scope-str {:source_id "s"
                         :output_scope "invalid"
                         :hashes base-hashes}
          bad-ptr-scope {:source_id "s"
                         :output_scope {:kind :json_pointer :pointer "no-leading-slash"}
                         :hashes base-hashes}
          bad-span-occ {:source_id "s"
                        :span {:exact "pinned quote" :match_mode :raw_markdown :occurrence 0}
                        :hashes base-hashes}
          bad-span-prefix {:source_id "s"
                           :span {:exact "pinned quote" :match_mode :raw_markdown :prefix 123}
                           :hashes base-hashes}]
      (doseq [cit [bad-scope-kind bad-scope-str bad-ptr-scope bad-span-occ bad-span-prefix]]
        (let [rep (drift/evaluate-drift [cit] {:source-store (constantly base-doc)})
              item (first (:results rep))]
          (is (= :quote_drift (:status item)) (pr-str cit))
          (is (= :invalid_anchor (:reason item)) (pr-str cit))
          (is (= :none (:evaluated_to item)) (pr-str cit))
          (is (false? (:short_circuited item)) (pr-str cit))))))

  (testing "single-citation evaluate-citation defaults to :full unless :check-mode :layered is passed"
    (let [container {:kind :paragraph :heading_path ["guide"] :index 0}
          span {:exact "pinned quote" :match_mode :raw_markdown}
          pinned (pin-anchor base-doc container span)
          corrupted {:source_id "src-doc"
                     :path "docs/guide.md"
                     :container container
                     :span span
                     :hashes (assoc pinned :quote_sha256 (str "sha256:" (apply str (repeat 64 "0"))))}
          default-item (drift/evaluate-citation corrupted nil (constantly base-doc))
          layered-item (drift/evaluate-citation corrupted nil (constantly base-doc) {:check-mode :layered})]
      (is (= :quote_drift (:status default-item)))
      (is (= :span (:evaluated_to default-item)))
      (is (false? (:short_circuited default-item)))
      (is (= :fresh (:status layered-item)))
      (is (= :file (:evaluated_to layered-item)))
      (is (true? (:short_circuited layered-item))))))

(deftest policy-inherited-html-exclude-and-cache-isolation-test
  (let [html-v1 (str "<!doctype html><html><body>"
                     "<section id=\"limits\">"
                     "<nav class=\"toc\">TOC v1</nav>"
                     "<div class=\"currency-toggle\">USD</div>"
                     "<p>Context limit is 200k tokens.</p>"
                     "<time class=\"updated\">Updated 1m ago</time>"
                     "</section></body></html>")
        html-v2 (-> html-v1
                    (string/replace "TOC v1" "TOC v2")
                    (string/replace "USD" "EUR")
                    (string/replace "Updated 1m ago" "Updated 5h ago"))
        profiles {"docs-site" {:extends "volatile-web"
                               :html_exclude ["nav.toc" "time.updated"]}}
        sources {"web-limits" {:path "snapshots/limits.html"
                               :profile "docs-site"
                               :witness {:witness_id "w-limits"
                                         :kind :web_doc
                                         :url "https://example.org/limits"}}}
        ;; Effective exclude for cit-inherited = ["nav.toc" "time.updated" ".currency-toggle"]
        eff-container {:kind :html_element
                       :selector "section#limits"
                       :exclude ["nav.toc" "time.updated" ".currency-toggle"]}
        span {:exact "Context limit is 200k tokens." :match_mode :rendered_text}
        pinned-inherited (pin-anchor html-v1 eff-container span)
        ;; Effective exclude for cit-opt-out = [] (inherit_exclude: false)
        opt-out-container {:kind :html_element
                           :selector "section#limits"
                           :inherit_exclude false}
        pinned-opt-out (pin-anchor html-v1 opt-out-container span)
        cit-inherited {:citation_id "c-inh"
                       :source_id "web-limits"
                       :container {:kind :html_element
                                   :selector "section#limits"
                                   :exclude [".currency-toggle"]}
                       :span span
                       :hashes pinned-inherited}
        cit-opt-out {:citation_id "c-opt-out"
                     :source_id "web-limits"
                     :container opt-out-container
                     :span span
                     :hashes pinned-opt-out}
        rep (drift/evaluate-drift [cit-inherited cit-opt-out]
                                  {:sources sources
                                   :profiles profiles
                                   :strict? true
                                   :source-store (constantly html-v2)})
        [r-inh r-opt] (:results rep)]
    ;; Single file parsed once, but two distinct effective exclusion policies -> 2 container evaluations!
    (is (= 1 (get-in rep [:stats :sources_loaded])))
    (is (= 1 (get-in rep [:stats :files_parsed])))
    (is (= 2 (get-in rep [:stats :containers_evaluated])))
    (is (= :fresh (:status r-inh)))
    (is (= :outer_churn_suppressed (:reason r-inh)))
    (is (true? (:outer_churn_suppressed r-inh)))
    (is (= 1 (get-in rep [:summary :suppressed_outer_churn])))
    (is (= :container (:evaluated_to r-inh)))
    (is (true? (:short_circuited r-inh)))
    (is (= :context_drift (:status r-opt)))
    (is (= :span (:evaluated_to r-opt)))
    (is (false? (:short_circuited r-opt))))

  (testing "explicit inherit_exclude: true shares Level 2 container cache entry with omitted inherit_exclude"
    (let [html-v1 "<!doctype html><html><body><header>H1</header><article id=\"a\"><nav class=\"toc\">T1</nav><p>Alpha.</p><p>Beta.</p></article></body></html>"
          html-v2 "<!doctype html><html><body><header>H2</header><article id=\"a\"><nav class=\"toc\">T2</nav><p>Alpha.</p><p>Beta.</p></article></body></html>"
          profiles {"site" {:extends "volatile-web" :html_exclude ["nav.toc"]}}
          sources {"w" {:path "p.html" :profile "site" :witness {:witness_id "w1" :kind :web_doc :url "https://example.org"}}}
          eff-container {:kind :html_element :selector "article#a" :exclude ["nav.toc"]}
          h1 (pin-anchor html-v1 eff-container {:exact "Alpha." :match_mode :rendered_text})
          h2 (pin-anchor html-v1 eff-container {:exact "Beta." :match_mode :rendered_text})
          cit1 {:source_id "w" :container {:kind :html_element :selector "article#a"} :span {:exact "Alpha." :match_mode :rendered_text} :hashes h1}
          cit2 {:source_id "w" :container {:kind :html_element :selector "article#a" :inherit_exclude true} :span {:exact "Beta." :match_mode :rendered_text} :hashes h2}
          rep (drift/evaluate-drift [cit1 cit2] {:sources sources :profiles profiles :source-store (constantly html-v2)})]
      (is (= 1 (get-in rep [:stats :files_parsed])))
      (is (= 1 (get-in rep [:stats :containers_evaluated])))
      (is (= 2 (get-in rep [:stats :short_circuited_container]))))))

(defspec layered-and-full-modes-always-agree-on-valid-pinned-citations 50
  (prop/for-all [edit-kind (gen/elements [:unchanged :outer :rewrap :semantic :quote])
                 doc-kind (gen/elements [:markdown-raw :markdown-rendered :html])
                 noise (gen/not-empty gen/string-alphanumeric)]
                (let [[orig edited container span]
                      (case doc-kind
                        :markdown-raw
                        (let [d "# Heading\n\nAlpha line one\nwith beta quote.\n\n## Tail\n\nEnd.\n"]
                          [d
                           (case edit-kind
                             :unchanged d
                             :outer (str d "\nExtra " noise "\n")
                             :rewrap (string/replace d "Alpha line one\nwith beta quote." "Alpha line one with beta quote.")
                             :semantic (string/replace d "Alpha line one" (str "Changed " noise))
                             :quote (string/replace d "beta quote" (str "mutated " noise)))
                           {:kind :paragraph :heading_path ["heading"] :index 0}
                           {:exact "beta quote" :match_mode :raw_markdown}])

                        :markdown-rendered
                        (let [d "# Heading\n\nSee [beta quote][r] here.\n\n## Tail\n\nEnd.\n"]
                          [d
                           (case edit-kind
                             :unchanged d
                             :outer (str d "\n[r]: https://example.org/" noise "\n")
                             :rewrap (string/replace d "See [beta quote][r] here." "See [beta quote][r]\nhere.")
                             :semantic (string/replace d "here." (str noise "."))
                             :quote (string/replace d "beta quote" (str "mutated " noise)))
                           {:kind :paragraph :heading_path ["heading"] :index 0}
                           {:exact "[beta quote][r]" :match_mode :rendered_text}])

                        :html
                        (let [d "<html><body><header>H1</header><article id=\"a\"><div class=\"c\">x</div><p>Lead prose.</p><p>Beta quote.</p></article></body></html>"]
                          [d
                           (case edit-kind
                             :unchanged d
                             :outer (string/replace d "H1" (str "H-" noise))
                             :rewrap (string/replace d "Lead prose." "Lead\nprose.")
                             :semantic (string/replace d "Lead prose." (str "Edited " noise "."))
                             :quote (string/replace d "Beta quote." (str "Mutated " noise ".")))
                           {:kind :html_element :selector "article#a" :exclude [".c"]}
                           {:exact "Beta quote." :match_mode :rendered_text}]))
                      pinned (pin-anchor orig container span)
                      cit {:source_id "s" :path "p" :container container :span span :hashes pinned}
                      layered (drift/evaluate-drift [cit] {:check-mode :layered :source-store (constantly edited)})
                      full (drift/evaluate-drift [cit] {:check-mode :full :source-store (constantly edited)})
                      l-item (first (:results layered))
                      f-item (first (:results full))]
                  (and (= (select-keys l-item [:status :reason :rewrap_only :failed])
                          (select-keys f-item [:status :reason :rewrap_only :failed]))
                       (result/ok? (schema/validate :citena/DriftReport layered))
                       (result/ok? (schema/validate :citena/DriftReport full))))))

(deftest quiet-outer-churn-suppression-and-no-suppress-test
  (let [html-v1 "<html><body><header>Date 2026-12-20</header><article id=\"a\"><p>Lead prose.</p><p>Stable quote.</p></article></body></html>"
        html-outer "<html><body><header>Date 2026-12-21 nonce=999</header><article id=\"a\"><p>Lead prose.</p><p>Stable quote.</p></article></body></html>"
        html-context "<html><body><header>Date 2026-12-21</header><article id=\"a\"><p>Changed lead prose.</p><p>Stable quote.</p></article></body></html>"
        html-quote "<html><body><header>Date 2026-12-21</header><article id=\"a\"><p>Lead prose.</p><p>Changed quote.</p></article></body></html>"
        md-v1 "# Spec\n\nStatic prose.\n\n## Footer\n\nFooter v1.\n"
        md-outer "# Spec\n\nStatic prose.\n\n## Footer\n\nFooter v2.\n"
        sources {"web-vol" {:path "web.html"
                            :profile "volatile-web"
                            :witness {:witness_id "w-vol" :kind :web_doc :url "https://example.org/vol"}}
                 "static-doc" {:path "guide.md"
                               :profile "static-file"
                               :witness {:witness_id "w-stat"
                                         :kind :git_file
                                         :repo "https://example.org/r.git"
                                         :rev "0123456789abcdef"
                                         :path "guide.md"}}}
        html-cont {:kind :html_element :selector "article#a"}
        html-span {:exact "Stable quote." :match_mode :rendered_text}
        md-cont {:kind :paragraph :heading_path ["Spec"] :index 0}
        md-span {:exact "Static prose." :match_mode :raw_markdown}
        cit-vol {:citation_id "c-vol"
                 :source_id "web-vol"
                 :container html-cont
                 :span html-span
                 :hashes (pin-anchor html-v1 html-cont html-span)}
        cit-stat {:citation_id "c-stat"
                  :source_id "static-doc"
                  :container md-cont
                  :span md-span
                  :hashes (pin-anchor md-v1 md-cont md-span)}
        store-for (fn [web-body md-body]
                    (fn [{:keys [source-id]}]
                      (case source-id
                        "web-vol" web-body
                        "static-doc" md-body
                        nil)))]

    (testing "mixed project with fail_on [:quote_drift :ambient_update] suppresses volatile outer churn while failing static outer churn"
      (let [rep (drift/evaluate-drift [cit-vol cit-stat]
                                      {:sources sources
                                       :strict? true
                                       :fail-on [:quote_drift :ambient_update]
                                       :source-store (store-for html-outer md-outer)})
            [r-vol r-stat] (:results rep)]
        (is (result/ok? (schema/validate :citena/DriftReport rep)))
        (is (= :fresh (:status r-vol)))
        (is (= :outer_churn_suppressed (:reason r-vol)))
        (is (true? (:outer_churn_suppressed r-vol)))
        (is (false? (:failed r-vol)))
        (is (= :ambient_update (:status r-stat)))
        (is (= :ambient_edit (:reason r-stat)))
        (is (nil? (:outer_churn_suppressed r-stat)))
        (is (true? (:failed r-stat)))
        (is (= 1 (get-in rep [:summary :suppressed_outer_churn])))
        (is (= 1 (get-in rep [:summary :fresh])))
        (is (= 1 (get-in rep [:summary :ambient_update])))
        (is (= 1 (get-in rep [:summary :failed])))))

    (testing ":no-suppress? true disables outer_churn: suppress globally and restores raw :ambient_update"
      (let [rep (drift/evaluate-drift [cit-vol]
                                      {:sources sources
                                       :strict? true
                                       :fail-on [:quote_drift :ambient_update]
                                       :no-suppress? true
                                       :source-store (store-for html-outer md-v1)})
            r-vol (first (:results rep))]
        (is (result/ok? (schema/validate :citena/DriftReport rep)))
        (is (= :ambient_update (:status r-vol)))
        (is (= :ambient_edit (:reason r-vol)))
        (is (nil? (:outer_churn_suppressed r-vol)))
        (is (true? (:failed r-vol)))
        (is (= 0 (get-in rep [:summary :suppressed_outer_churn])))
        (is (= 1 (get-in rep [:summary :ambient_update])))))

    (testing "context_drift and quote_drift on outer_churn: suppress are never suppressed"
      (let [rep-ctx (drift/evaluate-drift [cit-vol]
                                          {:sources sources
                                           :strict? true
                                           :source-store (store-for html-context md-v1)})
            rep-qt (drift/evaluate-drift [cit-vol]
                                         {:sources sources
                                          :strict? true
                                          :source-store (store-for html-quote md-v1)})
            r-ctx (first (:results rep-ctx))
            r-qt (first (:results rep-qt))]
        (is (= :context_drift (:status r-ctx)))
        (is (= :semantic_edit (:reason r-ctx)))
        (is (nil? (:outer_churn_suppressed r-ctx)))
        (is (true? (:failed r-ctx)))
        (is (= 0 (get-in rep-ctx [:summary :suppressed_outer_churn])))
        (is (= :quote_drift (:status r-qt)))
        (is (= :missing_span (:reason r-qt)))
        (is (nil? (:outer_churn_suppressed r-qt)))
        (is (true? (:failed r-qt)))
        (is (= 0 (get-in rep-qt [:summary :suppressed_outer_churn]))))))

  (testing "output_scope + span without container never silently suppresses adjacent edits inside output_scope, while spanless output_scope suppresses outer churn cleanly"
    (let [cli-v1 "Header v1\nFlags:\n  --strict: enabled\nEndFlags\nFooter v1\n"
          cli-inner-adj "Header v1\nFlags:\n  --strict: disabled\nEndFlags\nFooter v1\n"
          cli-outer "Header v2\nFlags:\n  --strict: enabled\nEndFlags\nFooter v2\n"
          scope {:kind :border_section :start "Flags:\n" :end "\nEndFlags"}
          span {:exact "--strict" :match_mode :raw_markdown}
          sources {"cli-vol" {:path "cli.txt"
                              :profile "volatile-cli"
                              :witness {:witness_id "w-cli"
                                        :kind :local_cli
                                        :command ["tool" "--help"]}}}
          h-with-span (get-in (anchor/resolve-anchor cli-v1 {:output_scope scope :span span}) [:value :hashes])
          h-spanless (get-in (anchor/resolve-anchor cli-v1 {:output_scope scope}) [:value :hashes])
          cit-with-span {:citation_id "c-sub" :source_id "cli-vol" :output_scope scope :span span :hashes h-with-span}
          cit-spanless {:citation_id "c-full" :source_id "cli-vol" :output_scope scope :hashes h-spanless}
          rep-sub (drift/evaluate-drift [cit-with-span]
                                        {:sources sources
                                         :fail-on [:quote_drift :ambient_update]
                                         :source-store (constantly cli-inner-adj)})
          rep-full-outer (drift/evaluate-drift [cit-spanless]
                                               {:sources sources
                                                :fail-on [:quote_drift :ambient_update]
                                                :source-store (constantly cli-outer)})
          rep-full-inner (drift/evaluate-drift [cit-spanless]
                                               {:sources sources
                                                :fail-on [:quote_drift :ambient_update]
                                                :source-store (constantly cli-inner-adj)})]
      ;; output_scope + span: NOT a hash-verified Level 2 boundary -> must NOT suppress.
      (is (= :ambient_update (get-in rep-sub [:results 0 :status])))
      (is (= :ambient_edit (get-in rep-sub [:results 0 :reason])))
      (is (nil? (get-in rep-sub [:results 0 :outer_churn_suppressed])))
      (is (true? (get-in rep-sub [:results 0 :failed])))
      (is (= 0 (get-in rep-sub [:summary :suppressed_outer_churn])))
      ;; Spanless output_scope: hash-verified Level 2 boundary -> suppresses outer churn, fails inner edit.
      (is (= :fresh (get-in rep-full-outer [:results 0 :status])))
      (is (= :outer_churn_suppressed (get-in rep-full-outer [:results 0 :reason])))
      (is (true? (get-in rep-full-outer [:results 0 :outer_churn_suppressed])))
      (is (false? (get-in rep-full-outer [:results 0 :failed])))
      (is (= 1 (get-in rep-full-outer [:summary :suppressed_outer_churn])))
      (is (= :quote_drift (get-in rep-full-inner [:results 0 :status]))))))

(defspec quiet-suppression-only-applies-to-container-verified-outer-churn 50
  (prop/for-all [edit-kind (gen/elements [:unchanged :outer :semantic :quote])
                 no-suppress? gen/boolean
                 noise (gen/not-empty gen/string-alphanumeric)]
                (let [orig "<html><body><header>H1</header><article id=\"a\"><p>Lead.</p><p>Quote.</p></article></body></html>"
                      edited (case edit-kind
                               :unchanged orig
                               :outer (string/replace orig "H1" (str "H-" noise))
                               :semantic (string/replace orig "Lead." (str "Lead-" noise "."))
                               :quote (string/replace orig "Quote." (str "Quote-" noise ".")))
                      cont {:kind :html_element :selector "article#a"}
                      span {:exact "Quote." :match_mode :rendered_text}
                      sources {"w" {:path "p.html"
                                    :profile "volatile-web"
                                    :witness {:witness_id "w1" :kind :web_doc :url "https://example.org"}}}
                      cit {:source_id "w" :container cont :span span :hashes (pin-anchor orig cont span)}
                      rep (drift/evaluate-drift [cit]
                                                {:sources sources
                                                 :strict? true
                                                 :fail-on [:quote_drift :ambient_update]
                                                 :no-suppress? no-suppress?
                                                 :source-store (constantly edited)})
                      item (first (:results rep))]
                  (and (result/ok? (schema/validate :citena/DriftReport rep))
                       (case edit-kind
                         :unchanged (and (= :fresh (:status item))
                                         (= :unchanged (:reason item))
                                         (= 0 (get-in rep [:summary :suppressed_outer_churn])))
                         :outer (if no-suppress?
                                  (and (= :ambient_update (:status item))
                                       (= :ambient_edit (:reason item))
                                       (true? (:failed item))
                                       (= 0 (get-in rep [:summary :suppressed_outer_churn])))
                                  (and (= :fresh (:status item))
                                       (= :outer_churn_suppressed (:reason item))
                                       (true? (:outer_churn_suppressed item))
                                       (false? (:failed item))
                                       (= 1 (get-in rep [:summary :suppressed_outer_churn]))))
                         :semantic (and (= :context_drift (:status item))
                                        (true? (:failed item))
                                        (= 0 (get-in rep [:summary :suppressed_outer_churn])))
                         :quote (and (= :quote_drift (:status item))
                                     (true? (:failed item))
                                     (= 0 (get-in rep [:summary :suppressed_outer_churn]))))))))

(deftest code-ref-staleness-detection-test
  (let [probe-v1 "(ns probe)\n(defn run [] {:passed true})\n"
        probe-v2 "(ns probe)\n(defn run [] {:passed false})\n"
        exp-output "{\"result\":\"ok\"}\n"
        probe-v1-sha (hash/sha256-string probe-v1)
        exp-sha (hash/sha256-string exp-output)
        base-sources {"src-probe" {:path "scripts/probe.clj"
                                   :snapshot {:sha256 probe-v1-sha}
                                   :witness {:witness_id "w-probe"
                                             :kind :git_file
                                             :repo "https://example.org/repo.git"
                                             :rev "0123456789abcdef"
                                             :path "scripts/probe.clj"}}
                      "src-exp" {:path "artifacts/exp.json"
                                 :snapshot {:sha256 exp-sha}
                                 :witness {:witness_id "w-exp"
                                           :kind :experiment
                                           :experiment_id "exp-probe-1"
                                           :observed_at "2026-04-01T12:00:00Z"
                                           :attestation {:tier :local_reproducible
                                                         :repo "https://example.org/repo.git"
                                                         :rev "0123456789abcdef"
                                                         :env_lock_sha256 probe-v1-sha
                                                         :command ["clojure" "-M:probe"]
                                                         :stdout_sha256 exp-sha}
                                           :code_ref {:source_id "src-probe"
                                                      :rev "0123456789abcdef"}}}}
        cit {:citation_id "cit-exp" :source_id "src-exp" :mode :cite}]
    (testing "fresh when both experiment artifact and code_ref Git file match"
      (let [rep (drift/evaluate-drift [cit]
                                      {:sources base-sources
                                       :source-store (fn [{:keys [source-id]}]
                                                       (case source-id
                                                         "src-probe" probe-v1
                                                         "src-exp" exp-output
                                                         nil))})
            item (first (:results rep))]
        (is (result/ok? (schema/validate :citena/DriftReport rep)))
        (is (= :fresh (:status item)))
        (is (false? (:failed item)))
        (is (= :fresh (get-in item [:code_ref_status :status])))
        (is (= :unchanged (get-in item [:code_ref_status :reason])))
        (is (nil? (get-in rep [:summary :stale_code_refs])))))

    (testing "editing the referenced Git file flags code_ref staleness orthogonally without mutating 4-state artifact status"
      (let [rep (drift/evaluate-drift [cit]
                                      {:sources base-sources
                                       :source-store (fn [{:keys [source-id]}]
                                                       (case source-id
                                                         "src-probe" probe-v2
                                                         "src-exp" exp-output
                                                         nil))})
            item (first (:results rep))]
        (is (result/ok? (schema/validate :citena/DriftReport rep)))
        (is (= :fresh (:status item)))
        (is (= :unchanged (:reason item)))
        (is (true? (:failed item)))
        (is (= :stale (get-in item [:code_ref_status :status])))
        (is (= :hash_mismatch (get-in item [:code_ref_status :reason])))
        (is (= 1 (get-in rep [:summary :stale_code_refs])))
        (is (= 1 (get-in rep [:summary :failed])))))

    (testing "changing the Git witness rev flags code_ref :rev_mismatch staleness"
      (let [bumped-sources (assoc-in base-sources ["src-probe" :witness :rev] "fedcba9876543210")
            rep (drift/evaluate-drift [cit]
                                      {:sources bumped-sources
                                       :source-store (fn [{:keys [source-id]}]
                                                       (case source-id
                                                         "src-probe" probe-v1
                                                         "src-exp" exp-output
                                                         nil))})
            item (first (:results rep))]
        (is (result/ok? (schema/validate :citena/DriftReport rep)))
        (is (true? (:failed item)))
        (is (= :stale (get-in item [:code_ref_status :status])))
        (is (= :rev_mismatch (get-in item [:code_ref_status :reason])))))))

(deftest excerpt-snapshot-drift-parity-test
  (let [excerpt-v1 "# Intro\n\nAmbient line.\n\n## Rule\n\nKeep quote intact here.\n"
        excerpt-ambient (string/replace excerpt-v1 "Ambient line." "Updated ambient line.")
        excerpt-context (string/replace excerpt-v1 "Keep quote intact here." "Keep quote intact now.")
        excerpt-quote (string/replace excerpt-v1 "quote intact" "quote altered")
        cont {:kind :heading_section :heading_path ["intro" "rule"]}
        span {:exact "quote intact" :match_mode :raw_markdown}
        hashes (pin-anchor excerpt-v1 cont span)
        upstream-sha (str "sha256:" (apply str (repeat 64 "9")))
        sources {"ex-anchored" {:path "ex.md"
                                :snapshot {:sha256 (:file_sha256 hashes)
                                           :mode :excerpt
                                           :excerpt {:lines [1 7]}
                                           :upstream_sha256 upstream-sha}
                                :witness {:witness_id "w-ex"
                                          :kind :web_doc
                                          :url "https://example.org/ex.md"}}
                 "ex-snap-only" {:path "ex.md"
                                 :snapshot {:sha256 (:file_sha256 hashes)
                                            :mode :excerpt
                                            :excerpt {:lines [1 7]}
                                            :upstream_sha256 upstream-sha}
                                 :witness {:witness_id "w-ex-only"
                                           :kind :web_doc
                                           :url "https://example.org/ex.md"}}}
        cit {:source_id "ex-anchored" :mode :cite :container cont :span span :hashes hashes}]
    (testing "mode: excerpt reports fresh, ambient_update, context_drift, and quote_drift identically to verbatim"
      (is (= :fresh (get-in (drift/evaluate-drift [cit] {:sources sources :source-store (constantly excerpt-v1)})
                            [:results 0 :status])))
      (is (= :ambient_update (get-in (drift/evaluate-drift [cit] {:sources sources :source-store (constantly excerpt-ambient)})
                                     [:results 0 :status])))
      (is (= :context_drift (get-in (drift/evaluate-drift [cit] {:sources sources :source-store (constantly excerpt-context)})
                                    [:results 0 :status])))
      (is (= :quote_drift (get-in (drift/evaluate-drift [cit] {:sources sources :source-store (constantly excerpt-quote)})
                                  [:results 0 :status]))))

    (testing "mode: excerpt fails closed on snapshot.sha256 mismatch"
      (let [rep (drift/evaluate-drift [{:source_id "ex-snap-only" :mode :cite}]
                                      {:sources sources :strict? true :source-store (constantly excerpt-ambient)})
            item (first (:results rep))]
        (is (= :quote_drift (:status item)))
        (is (= :snapshot_mismatch (:reason item)))
        (is (true? (:failed item)))))))
