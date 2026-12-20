(ns citena.drift-test
  (:require
   [citena.anchor :as anchor]
   [citena.defaults :as defaults]
   [citena.drift :as drift]
   [citena.hash :as hash]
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
                                      :kind :git_span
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
        (is (= :no-local-snapshot (:reason (get by-id "c-web"))))
        (is (false? (:failed (get by-id "c-web"))))
        (is (= :unanchored (:status (get by-id "c-cli"))))
        (is (= :no-local-snapshot (:reason (get by-id "c-cli"))))
        (is (= :unanchored (:status (get by-id "c-exp"))))
        (is (= :unanchored-witness (:reason (get by-id "c-exp"))))
        (is (= :unanchored (:status (get by-id "c-bib"))))
        (is (= :unanchored-witness (:reason (get by-id "c-bib"))))))

    (testing "opting :unanchored into :fail-on marks unanchored items as failed"
      (let [report (drift/evaluate-drift unanchored-cits
                                         {:sources sources
                                          :strict? false
                                          :fail-on [:quote-drift :unanchored]
                                          :source-store nil})]
        (is (= 4 (get-in report [:summary :unanchored])))
        (is (= 4 (get-in report [:summary :failed])))
        (is (every? :failed (:results report)))
        (is (result/ok? (schema/validate :citena/DriftReport report)))))

    (testing "missing git_span, local_file, and anchored web_doc citations still fail as quote-drift / missing-file"
      (let [span {:exact "pinned quote" :match_mode :raw_markdown}
            hashes (pin-anchor base-doc nil span)
            anchored-cits [{:citation_id "c-git" :source_id "src-git" :span span :hashes hashes}
                           {:citation_id "c-local" :source_id "src-local" :span span :hashes hashes}
                           {:citation_id "c-web-anchored" :source_id "src-web" :path "snap.md" :span span :hashes hashes}]
            report (drift/evaluate-drift anchored-cits
                                         {:sources sources
                                          :strict? false
                                          :source-store nil})]
        (is (= 3 (get-in report [:summary :quote-drift])))
        (is (= 0 (get-in report [:summary :unanchored])))
        (is (= 3 (get-in report [:summary :failed])))
        (is (every? #(and (= :quote-drift (:status %))
                          (= :missing-file (:reason %))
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
                                 :witness {:witness_id "w-web-1"
                                           :kind :web_doc
                                           :url "https://example.org/guide"
                                           :snapshot_sha256 base-sha
                                           :etag "\"v1\""
                                           :last_modified "Tue, 01 Apr 2026 12:00:00 GMT"}}
                 "web-snap-only" {:path "snapshots/guide.md"
                                  :witness {:witness_id "w-web-2"
                                            :kind :web_doc
                                            :url "https://example.org/guide"
                                            :snapshot_sha256 base-sha}}
                 "web-no-digest" {:path "snapshots/guide.md"
                                  :witness {:witness_id "w-web-3"
                                            :kind :web_doc
                                            :url "https://example.org/guide"}}
                 "cli-anchored" {:path "snapshots/cli.txt"
                                 :witness {:witness_id "w-cli-1"
                                           :kind :local_cli
                                           :command ["tool" "features" "list"]
                                           :snapshot_sha256 cli-sha}}
                 "cli-snap-only" {:path "snapshots/cli.txt"
                                  :witness {:witness_id "w-cli-2"
                                            :kind :local_cli
                                            :command ["tool" "features" "list"]
                                            :snapshot_sha256 cli-sha}}
                 "web-private" {:path "private/internal-doc.md"
                                :witness {:witness_id "w-web-priv"
                                          :kind :web_doc
                                          :url "https://internal.example/doc"
                                          :private true
                                          :snapshot_sha256 base-sha}}}
        anchored-web-cit {:source_id "web-anchored" :container container :span span :hashes pinned}
        anchored-cli-cit {:source_id "cli-anchored" :span cli-span :hashes cli-hashes}]

    (testing "anchored mounted web_doc snapshot evaluates 4-state drift with ambient-update on outer chrome churn"
      (let [border-span {:start "with the " :end " here." :match_mode :raw_markdown}
            border-pinned (pin-anchor base-doc container border-span)
            border-cit {:source_id "web-anchored" :container container :span border-span :hashes border-pinned}
            fresh (drift/evaluate-drift [anchored-web-cit]
                                        {:sources sources :strict? true :source-store (constantly base-doc)})
            ambient (drift/evaluate-drift [anchored-web-cit]
                                          {:sources sources :strict? true :source-store (constantly churned-doc)})
            ambient-fail (drift/evaluate-drift [anchored-web-cit]
                                               {:sources sources
                                                :fail-on [:quote-drift :ambient-update]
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
        (is (= :ambient-update (get-in ambient [:results 0 :status])))
        (is (= :ambient-edit (get-in ambient [:results 0 :reason])))
        (is (false? (get-in ambient [:results 0 :failed])))
        (is (= :ambient-update (get-in ambient-fail [:results 0 :status])))
        (is (true? (get-in ambient-fail [:results 0 :failed])))
        (is (= :context-drift (get-in ctx [:results 0 :status])))
        (is (= :semantic-edit (get-in ctx [:results 0 :reason])))
        (is (true? (get-in ctx [:results 0 :failed])))
        (is (= :quote-drift (get-in quote-d [:results 0 :status])))
        (is (= :missing-span (get-in quote-d [:results 0 :reason])))
        (is (true? (get-in quote-d [:results 0 :failed])))
        (is (= :quote-drift (get-in border-quote-d [:results 0 :status])))
        (is (= :quote-changed (get-in border-quote-d [:results 0 :reason])))
        (is (true? (get-in border-quote-d [:results 0 :failed])))))

    (testing "anchored mounted snapshot folds witness.snapshot_sha256 into Level 1 file-match?"
      (let [pinned-to-churned (pin-anchor churned-doc container span)
            cit {:source_id "web-anchored" :container container :span span :hashes pinned-to-churned}
            report (drift/evaluate-drift [cit]
                                         {:sources sources :strict? true :source-store (constantly churned-doc)})]
        ;; hashes.file_sha256 matches churned-doc, but witness.snapshot_sha256 holds base-sha -> ambient-update
        (is (= :ambient-update (get-in report [:results 0 :status])))
        (is (= :ambient-edit (get-in report [:results 0 :reason])))
        (is (false? (get-in report [:results 0 :failed])))))

    (testing "anchored mounted local_cli whole-file snapshot preserves ambient-update on unrelated output lines"
      (let [fresh (drift/evaluate-drift [anchored-cli-cit]
                                        {:sources sources :strict? true :source-store (constantly cli-stdout)})
            ambient (drift/evaluate-drift [anchored-cli-cit]
                                          {:sources sources :strict? true :source-store (constantly cli-churned)})]
        (is (= :fresh (get-in fresh [:results 0 :status])))
        (is (= :ambient-update (get-in ambient [:results 0 :status])))
        (is (= :ambient-edit (get-in ambient [:results 0 :reason])))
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
        (is (= :quote-drift (get-in web-bad [:results 0 :status])))
        (is (= :snapshot-mismatch (get-in web-bad [:results 0 :reason])))
        (is (true? (get-in web-bad [:results 0 :failed])))
        (is (= :fresh (get-in cli-ok [:results 0 :status])))
        (is (= :quote-drift (get-in cli-bad [:results 0 :status])))
        (is (= :snapshot-mismatch (get-in cli-bad [:results 0 :reason])))
        (is (true? (get-in cli-bad [:results 0 :failed])))
        (is (result/ok? (schema/validate :citena/DriftReport web-bad)))))

    (testing "mounted snapshot with neither snapshot_sha256 nor anchor hashes stays :unanchored"
      (let [report (drift/evaluate-drift [{:source_id "web-no-digest" :mode :cite}]
                                         {:sources sources :strict? true :source-store (constantly base-doc)})]
        (is (= :unanchored (get-in report [:results 0 :status])))
        (is (= :unanchored-witness (get-in report [:results 0 :reason])))
        (is (false? (get-in report [:results 0 :failed])))))

    (testing "malformed partial anchors fail deterministically as quote-drift / invalid-anchor"
      (doseq [partial-cit [{:source_id "web-snap-only" :container container}
                           {:source_id "web-snap-only" :span span}
                           {:source_id "web-snap-only" :hashes pinned}
                           {:source_id "web-snap-only" :container container :span span}]]
        (let [mounted (drift/evaluate-drift [partial-cit]
                                            {:sources sources :source-store (constantly base-doc)})
              unmounted (drift/evaluate-drift [partial-cit]
                                              {:sources sources :source-store nil})]
          (is (= :quote-drift (get-in mounted [:results 0 :status])) (pr-str partial-cit))
          (is (= :invalid-anchor (get-in mounted [:results 0 :reason])) (pr-str partial-cit))
          (is (= :quote-drift (get-in unmounted [:results 0 :status])) (pr-str partial-cit))
          (is (= :invalid-anchor (get-in unmounted [:results 0 :reason])) (pr-str partial-cit)))))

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
                      fail-on (if fail-on-unanchored? [:quote-drift :unanchored] [:quote-drift])
                      rep (drift/evaluate-drift [{:source_id "s" :mode :cite}]
                                                {:sources {"s" {:witness w}}
                                                 :strict? strict?
                                                 :fail-on fail-on
                                                 :source-store nil})
                      item (first (:results rep))]
                  (and (contains? #{:fresh :ambient-update :context-drift :quote-drift} status)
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
        ptr-scope {:kind :json_pointer :pointer "/capabilities/hooks"}
        pinned-json (:hashes (:value (anchor/resolve-anchor json-orig {:output_scope ptr-scope})))
        sources {"cli-features" {:path "snapshots/features.txt"
                                 :witness {:witness_id "w-cli-feat"
                                           :kind :local_cli
                                           :command ["codex" "features" "list"]
                                           :snapshot_sha256 (hash/sha256-string features-orig)
                                           :output_scope cols-scope}}
                 "cli-json" {:path "snapshots/info.json"
                             :witness {:witness_id "w-cli-json"
                                       :kind :local_cli
                                       :command ["tool" "info" "--json"]
                                       :output_scope ptr-scope}}
                 "cli-private" {:path "private/secret-cli.txt"
                                :witness {:witness_id "w-cli-priv"
                                          :kind :local_cli
                                          :command ["secret-tool" "dump"]
                                          :private true
                                          :output_scope row-scope}}}]

    (testing "flipping unselected column classifies as ambient-update (exit 0) while changing selected column triggers quote-drift with scoped diff"
      (let [cit {:source_id "cli-features" :mode :cite :span span :hashes pinned-cols}
            fresh (drift/evaluate-drift [cit] {:sources sources :strict? true :source-store (constantly features-orig)})
            ambient (drift/evaluate-drift [cit] {:sources sources :strict? true :source-store (constantly features-unselected-changed)})
            drifted (drift/evaluate-drift [cit] {:sources sources :strict? false :source-store (constantly features-selected-changed)})]
        (is (= :fresh (get-in fresh [:results 0 :status])))
        (is (= :ambient-update (get-in ambient [:results 0 :status])))
        (is (= :ambient-edit (get-in ambient [:results 0 :reason])))
        (is (false? (get-in ambient [:results 0 :failed])))
        (is (= :quote-drift (get-in drifted [:results 0 :status])))
        (is (= :missing-span (get-in drifted [:results 0 :reason])))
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
        (is (= :ambient-update (get-in ambient [:results 0 :status])))
        (is (false? (get-in ambient [:results 0 :failed])))
        (is (= :quote-drift (get-in drifted [:results 0 :status])))
        (is (= :quote-changed (get-in drifted [:results 0 :reason])))
        (is (= "shell_tool stable" (get-in drifted [:results 0 :diff :actual])))))

    (testing "json_pointer + RFC 8785 JCS isolates key reordering and unrelated JSON fields as ambient-update"
      (let [cit {:source_id "cli-json" :mode :cite :hashes pinned-json}
            ambient (drift/evaluate-drift [cit] {:sources sources :strict? true :source-store (constantly json-reordered)})
            drifted (drift/evaluate-drift [cit] {:sources sources :strict? true :source-store (constantly json-drifted)})
            bad-ptr (drift/evaluate-drift [(assoc cit :output_scope {:kind :json_pointer :pointer "/missing"})]
                                          {:sources sources :strict? true :source-store (constantly json-orig)})]
        (is (= :ambient-update (get-in ambient [:results 0 :status])))
        (is (false? (get-in ambient [:results 0 :failed])))
        (is (= :quote-drift (get-in drifted [:results 0 :status])))
        (is (= :quote-changed (get-in drifted [:results 0 :reason])))
        (is (= "{\"v1\":false,\"v2\":false}" (get-in drifted [:results 0 :diff :actual])))
        (is (= :quote-drift (get-in bad-ptr [:results 0 :status])))
        (is (= :invalid-anchor (get-in bad-ptr [:results 0 :reason])))))

    (testing "private local_cli witness redacts scoped diffs and paths"
      (let [excerpt-placeholder (:redacted_excerpt_placeholder (defaults/section :privacy))
            path-placeholder (:redacted_path_placeholder (defaults/section :privacy))
            cit {:source_id "cli-private" :mode :cite :pinned_text "shell_tool beta" :hashes pinned-row}
            drifted (drift/evaluate-drift [cit] {:sources sources :source-store (constantly features-selected-changed)})
            item (get-in drifted [:results 0])]
        (is (= :quote-drift (:status item)))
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
        html-quote-drift (string/replace html-orig "Pinned quote line two." "Pinned quote line CHANGED.")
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
                             :witness {:witness_id "w-web-spec"
                                       :kind :web_doc
                                       :url "https://example.org/spec"
                                       :snapshot_sha256 (:file_sha256 pinned-hashes)}}}
        cit {:source_id "web-spec" :mode :cite}]
    (testing "outer chrome, class rotation, wrapper refactors, scripts/comments, and excluded widget mutations classify as ambient-update (exit 0 even under --strict)"
      (let [rep (drift/evaluate-drift [cit] {:sources sources :strict? true :source-store (constantly html-ambient)})
            item (get-in rep [:results 0])]
        (is (= :ambient-update (:status item)))
        (is (= :ambient-edit (:reason item)))
        (is (false? (:failed item)))
        (is (result/ok? (schema/validate :citena/DriftReport rep)))))

    (testing "rewrapping visible prose inside selector classifies as context-drift (:rewrap-only)"
      (let [rep (drift/evaluate-drift [cit] {:sources sources :strict? true :source-store (constantly html-rewrap)})
            item (get-in rep [:results 0])]
        (is (= :context-drift (:status item)))
        (is (= :rewrap-only (:reason item)))
        (is (true? (:rewrap_only item)))
        (is (true? (:failed item)))))

    (testing "editing non-cited visible prose inside selector classifies as context-drift (:semantic-edit)"
      (let [rep (drift/evaluate-drift [cit] {:sources sources :strict? true :source-store (constantly html-semantic)})
            item (get-in rep [:results 0])]
        (is (= :context-drift (:status item)))
        (is (= :semantic-edit (:reason item)))
        (is (false? (:rewrap_only item)))))

    (testing "editing cited span triggers quote-drift with stripped plain-text unified diff (zero raw HTML tags)"
      (let [rep (drift/evaluate-drift [cit] {:sources sources :strict? false :source-store (constantly html-quote-drift)})
            item (get-in rep [:results 0])]
        (is (= :quote-drift (:status item)))
        (is (= :missing-span (:reason item)))
        (is (true? (:failed item)))
        (is (string/includes? (get-in item [:diff :actual]) "Pinned quote line CHANGED."))
        (is (not (string/includes? (get-in item [:diff :actual]) "<article")))
        (is (not (string/includes? (get-in item [:diff :actual]) "copy-button")))))))
