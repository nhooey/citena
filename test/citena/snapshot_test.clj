(ns citena.snapshot-test
  (:require
   [cheshire.core :as json]
   [citena.anchor :as anchor]
   [citena.api :as api]
   [citena.hash :as hash]
   [citena.provider :as provider]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.snapshot :as snapshot]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]))

(defn- pin-hashes
  ([doc container span]
   (pin-hashes doc container span {}))
  ([doc container span opts]
   (let [res (anchor/resolve-anchor doc (cond-> {}
                                          (some? container) (assoc :container container)
                                          (some? span) (assoc :span span))
                                    opts)]
     (assert (result/ok? res) (pr-str res))
     (get-in res [:value :hashes]))))

(deftest snapshot-check-three-way-verdicts-test
  (let [html-v1 (str "<!doctype html><html><body>"
                     "<header data-nonce=\"n1\">Banner 2026-12-20</header>"
                     "<article id=\"limits\">"
                     "<nav class=\"toc\">TOC v1</nav>"
                     "<p>Context limit is 200k tokens (page rendered 2026-12-20 15:04 UTC).</p>"
                     "<time>2026-12-20</time>"
                     "</article></body></html>")
        html-outer (str "<!doctype html><html><body>"
                        "<header data-nonce=\"n2\">Banner 2026-12-21</header>"
                        "<article id=\"limits\">"
                        "<nav class=\"toc\">TOC v2</nav>"
                        "<p>Context limit is 200k tokens (page rendered 2026-12-21 08:30 UTC).</p>"
                        "<time>2026-12-21</time>"
                        "</article></body></html>")
        html-prose (str "<!doctype html><html><body>"
                        "<header data-nonce=\"n2\">Banner 2026-12-21</header>"
                        "<article id=\"limits\">"
                        "<nav class=\"toc\">TOC v2</nav>"
                        "<p>Context limit is 200k tokens (page rendered 2026-12-21 08:30 UTC).</p>"
                        "<p>New enterprise tier adds 1M tokens.</p>"
                        "<time>2026-12-21</time>"
                        "</article></body></html>")
        html-quote (string/replace html-outer "200k tokens" "256k tokens")
        html-missing-sel "<!doctype html><html><body><main><p>Different page.</p></main></body></html>"
        ignore-spans [{:start "(page rendered " :end " UTC)" :max_chars 48}]
        eff-cont {:kind :html_element :selector "article#limits" :exclude ["nav.toc" "time"]}
        span {:exact "Context limit is 200k tokens" :match_mode :rendered_text}
        hashes (pin-hashes html-v1 eff-cont span {:ignore-spans ignore-spans})
        v1-sha (:file_sha256 hashes)
        base-project {:sources {:schema_version 1
                                :profiles {"docs-site" {:extends "volatile-web"
                                                        :html_exclude ["nav.toc" "time"]
                                                        :ignore_spans ignore-spans}}
                                :sources {"web-limits" {:path "snapshots/limits.html"
                                                        :profile "docs-site"
                                                        :snapshot {:sha256 v1-sha}
                                                        :witness {:witness_id "w-limits"
                                                                  :kind :web_doc
                                                                  :url "https://example.org/limits"}}}}
                      :citations {:schema_version 1
                                  :citations [{:source_id "web-limits"
                                               :mode :cite
                                               :verification_status :verified
                                               :container {:kind :html_element :selector "article#limits"}
                                               :span span
                                               :hashes hashes}]}}]

    (testing ":identical short-circuits Level 1 with files_parsed == 0 and should_update false"
      (let [res (api/check-snapshot base-project html-v1 {:source-id "web-limits"})
            rep (:value res)]
        (is (result/ok? res) (pr-str res))
        (is (result/ok? (schema/validate :citena/SnapshotCheckReport rep)))
        (is (= :identical (:verdict rep)))
        (is (false? (:raw_changed rep)))
        (is (false? (:kernel_changed rep)))
        (is (false? (:should_update rep)))
        (is (= 0 (get-in rep [:stats :files_parsed])))
        (is (= 1 (get-in rep [:stats :short_circuited_file])))
        (is (= [] (:affected_citation_ids rep)))))

    (testing ":outer_churn_only suppresses update on outer_churn: suppress with files_parsed == 1"
      (let [res (api/check-snapshot base-project html-outer {:source-id "web-limits"})
            rep (:value res)]
        (is (result/ok? res) (pr-str res))
        (is (= :outer_churn_only (:verdict rep)))
        (is (true? (:raw_changed rep)))
        (is (false? (:kernel_changed rep)))
        (is (false? (:should_update rep)))
        (is (= 1 (get-in rep [:stats :files_parsed])))
        (is (= 1 (get-in rep [:stats :short_circuited_container])))
        (is (= [] (:affected_citation_ids rep)))))

    (testing ":outer_churn_only on outer_churn: report returns should_update true unless :kernel-only? true"
      (let [static-proj (assoc-in base-project [:sources :profiles "docs-site" :outer_churn] :report)
            res-default (api/check-snapshot static-proj html-outer {:source-id "web-limits"})
            res-kernel (api/check-snapshot static-proj html-outer {:source-id "web-limits"
                                                                   :kernel-only? true})]
        (is (result/ok? res-default) (pr-str res-default))
        (is (= :outer_churn_only (get-in res-default [:value :verdict])))
        (is (true? (get-in res-default [:value :should_update])))
        (is (result/ok? res-kernel) (pr-str res-kernel))
        (is (= :outer_churn_only (get-in res-kernel [:value :verdict])))
        (is (false? (get-in res-kernel [:value :should_update])))))

    (testing ":kernel_changed on visible container prose edit attaches unified diff and affected citation ID"
      (let [res (api/check-snapshot base-project html-prose
                                    {:source-id "web-limits"
                                     :source-store {"web-limits" {"snapshots/limits.html" html-v1}}})
            rep (:value res)]
        (is (result/ok? res) (pr-str res))
        (is (= :kernel_changed (:verdict rep)))
        (is (true? (:raw_changed rep)))
        (is (true? (:kernel_changed rep)))
        (is (true? (:should_update rep)))
        (is (= ["manifest#0"] (:affected_citation_ids rep)))
        (is (= :context_drift (get-in rep [:results 0 :status])))
        (is (string/includes? (get-in rep [:results 0 :diff :diff] "") "enterprise tier"))))

    (testing ":kernel_changed on quote edit and missing selector"
      (let [r-quote (api/check-snapshot base-project html-quote {:source-id "web-limits"})
            r-miss (api/check-snapshot base-project html-missing-sel {:source-id "web-limits"})]
        (is (= :kernel_changed (get-in r-quote [:value :verdict])))
        (is (true? (get-in r-quote [:value :should_update])))
        (is (= :quote_drift (get-in r-quote [:value :results 0 :status])))
        (is (= :kernel_changed (get-in r-miss [:value :verdict])))
        (is (true? (get-in r-miss [:value :should_update])))
        (is (= :missing_container (get-in r-miss [:value :results 0 :reason])))))))

(deftest snapshot-check-fail-safe-whole-file-unanchored-and-zero-citation-test
  (testing "whole-file anchored citation lacking Level 2 boundary fails safe to :kernel_changed even under --kernel-only"
    (let [md-v1 "# Title\n\nStable quote.\n\nFooter v1.\n"
          md-outer "# Title\n\nStable quote.\n\nFooter v2.\n"
          span {:exact "Stable quote." :match_mode :raw_markdown}
          hashes (pin-hashes md-v1 nil span)
          proj {:sources {:schema_version 1
                          :sources {"doc" {:path "docs/spec.md"
                                           :snapshot {:sha256 (:file_sha256 hashes)}
                                           :witness {:witness_id "w-doc"
                                                     :kind :web_doc
                                                     :url "https://example.org/spec"}}}}
                :citations {:schema_version 1
                            :citations [{:source_id "doc"
                                         :mode :cite
                                         :span span
                                         :hashes hashes}]}}
          res (api/check-snapshot proj md-outer {:source-id "doc" :kernel-only? true})]
      (is (result/ok? res) (pr-str res))
      (is (= :kernel_changed (get-in res [:value :verdict])))
      (is (true? (get-in res [:value :kernel_changed])))
      (is (true? (get-in res [:value :should_update])))
      (is (= ["manifest#0"] (get-in res [:value :affected_citation_ids])))))

  (testing "unanchored snapshot-only witness returns :identical on match and :kernel_changed on byte change"
    (let [v1 "version=1.0.0\n"
          v2 "version=1.0.1\n"
          v1-sha (hash/sha256-string v1)
          proj {:sources {:schema_version 1
                          :sources {"cli" {:path "snapshots/cli.txt"
                                           :profile "volatile-cli"
                                           :snapshot {:sha256 v1-sha}
                                           :witness {:witness_id "w-cli"
                                                     :kind :local_cli
                                                     :command ["tool" "--version"]}}}}
                :citations {:schema_version 1
                            :citations [{:source_id "cli" :mode :cite}]}}
          r-id (api/check-snapshot proj v1 {:source-id "cli"})
          r-ch (api/check-snapshot proj v2 {:source-id "cli" :kernel-only? true})]
      (is (= :identical (get-in r-id [:value :verdict])))
      (is (false? (get-in r-id [:value :should_update])))
      (is (= :kernel_changed (get-in r-ch [:value :verdict])))
      (is (true? (get-in r-ch [:value :should_update])))))

  (testing "zero-citation source with default container compares against mounted baseline and fails safe without baseline or boundary"
    (let [html-v1 "<html><body><header>H1</header><article id=\"a\"><p>Stable.</p></article></body></html>"
          html-outer "<html><body><header>H2</header><article id=\"a\"><p>Stable.</p></article></body></html>"
          html-inner "<html><body><header>H2</header><article id=\"a\"><p>Changed.</p></article></body></html>"
          proj-with-cont {:sources {:schema_version 1
                                    :sources {"web" {:path "page.html"
                                                     :profile "volatile-web"
                                                     :container {:kind :html_element :selector "article#a"}
                                                     :witness {:witness_id "w-web"
                                                               :kind :web_doc
                                                               :url "https://example.org/p"}}}}}
          proj-no-cont {:sources {:schema_version 1
                                  :sources {"web" {:path "page.html"
                                                   :profile "volatile-web"
                                                   :witness {:witness_id "w-web"
                                                             :kind :web_doc
                                                             :url "https://example.org/p"}}}}}
          baseline-store {"web" {"page.html" html-v1}}
          r-id (api/check-snapshot proj-with-cont html-v1 {:source-id "web" :source-store baseline-store})
          r-outer (api/check-snapshot proj-with-cont html-outer {:source-id "web" :source-store baseline-store})
          r-inner (api/check-snapshot proj-with-cont html-inner {:source-id "web" :source-store baseline-store})
          r-no-base (api/check-snapshot proj-with-cont html-outer {:source-id "web" :kernel-only? true})
          r-no-bound (api/check-snapshot proj-no-cont html-outer {:source-id "web"
                                                                  :source-store baseline-store
                                                                  :kernel-only? true})]
      (is (= :identical (get-in r-id [:value :verdict])))
      (is (= 0 (get-in r-id [:value :stats :files_parsed])))
      (is (false? (get-in r-id [:value :should_update])))
      (is (= :outer_churn_only (get-in r-outer [:value :verdict])))
      (is (= 1 (get-in r-outer [:value :stats :files_parsed])))
      (is (false? (get-in r-outer [:value :should_update])))
      (is (= :kernel_changed (get-in r-inner [:value :verdict])))
      (is (true? (get-in r-inner [:value :should_update])))
      (is (= :kernel_changed (get-in r-no-base [:value :verdict])))
      (is (true? (get-in r-no-base [:value :should_update])))
      (is (= :kernel_changed (get-in r-no-bound [:value :verdict])))
      (is (true? (get-in r-no-bound [:value :should_update])))))

  (testing "output_scope + span without container fails safe to :kernel_changed even under --kernel-only, and zero-citation fallback never uses sub-span quote_sha256"
    (let [cli-v1 "Header v1\nFlags:\n  --strict: enabled\nEndFlags\nFooter v1\n"
          cli-inner-adj "Header v1\nFlags:\n  --strict: disabled\nEndFlags\nFooter v1\n"
          scope {:kind :border_section :start "Flags:\n" :end "\nEndFlags"}
          span {:exact "--strict" :match_mode :raw_markdown}
          hashes (get-in (anchor/resolve-anchor cli-v1 {:output_scope scope :span span}) [:value :hashes])
          proj-cited {:sources {:schema_version 1
                                :sources {"cli" {:path "cli.txt"
                                                 :profile "volatile-cli"
                                                 :snapshot {:sha256 (:file_sha256 hashes)}
                                                 :witness {:witness_id "w-cli"
                                                           :kind :local_cli
                                                           :command ["tool" "--help"]}}}}
                      :citations {:schema_version 1
                                  :citations [{:source_id "cli"
                                               :mode :cite
                                               :output_scope scope
                                               :span span
                                               :check_policy {:outer_churn :report}
                                               :hashes hashes}]}}
          proj-zero {:sources {:schema_version 1
                               :sources {"cli" {:path "cli.txt"
                                                :profile "volatile-cli"
                                                :output_scope scope
                                                :span span
                                                :hashes hashes
                                                :witness {:witness_id "w-cli"
                                                          :kind :local_cli
                                                          :command ["tool" "--help"]}}}}}
          res-cited (api/check-snapshot proj-cited cli-inner-adj {:source-id "cli" :kernel-only? true})
          res-zero (api/check-snapshot proj-zero cli-inner-adj {:source-id "cli" :kernel-only? true})]
      (is (result/ok? res-cited) (pr-str res-cited))
      (is (= :kernel_changed (get-in res-cited [:value :verdict])))
      (is (true? (get-in res-cited [:value :kernel_changed])))
      (is (true? (get-in res-cited [:value :should_update])))
      (is (= ["manifest#0"] (get-in res-cited [:value :affected_citation_ids])))
      (is (result/ok? res-zero) (pr-str res-zero))
      (is (= :kernel_changed (get-in res-zero [:value :verdict])))
      (is (true? (get-in res-zero [:value :should_update])))))

  (testing "mixed citation outer_churn overrides report self-consistent :outer_churn matching :should_update"
    (let [html-v1 "<html><body><header>H1</header><article id=\"a\"><p>Alpha.</p><p>Beta.</p></article></body></html>"
          html-outer "<html><body><header>H2</header><article id=\"a\"><p>Alpha.</p><p>Beta.</p></article></body></html>"
          cont {:kind :html_element :selector "article#a"}
          h1 (pin-hashes html-v1 cont {:exact "Alpha." :match_mode :rendered_text})
          h2 (pin-hashes html-v1 cont {:exact "Beta." :match_mode :rendered_text})
          ;; Volatile source with one citation overriding outer_churn: report -> :outer_churn :report, :should_update true
          proj-vol-mixed {:sources {:schema_version 1
                                    :sources {"web" {:path "p.html"
                                                     :profile "volatile-web"
                                                     :snapshot {:sha256 (:file_sha256 h1)}
                                                     :witness {:witness_id "w1"
                                                               :kind :web_doc
                                                               :url "https://example.org"}}}}
                          :citations {:schema_version 1
                                      :citations [{:source_id "web"
                                                   :mode :cite
                                                   :container cont
                                                   :span {:exact "Alpha." :match_mode :rendered_text}
                                                   :hashes h1}
                                                  {:source_id "web"
                                                   :mode :cite
                                                   :container cont
                                                   :span {:exact "Beta." :match_mode :rendered_text}
                                                   :check_policy {:outer_churn :report}
                                                   :hashes h2}]}}
          ;; Static source with all citations overriding outer_churn: suppress -> :outer_churn :suppress, :should_update false
          proj-stat-suppressed {:sources {:schema_version 1
                                          :sources {"web" {:path "p.html"
                                                           :profile "static-file"
                                                           :snapshot {:sha256 (:file_sha256 h1)}
                                                           :witness {:witness_id "w1"
                                                                     :kind :web_doc
                                                                     :url "https://example.org"}}}}
                                :citations {:schema_version 1
                                            :citations [{:source_id "web"
                                                         :mode :cite
                                                         :container cont
                                                         :span {:exact "Alpha." :match_mode :rendered_text}
                                                         :check_policy {:outer_churn :suppress}
                                                         :hashes h1}]}}
          r-mixed (api/check-snapshot proj-vol-mixed html-outer {:source-id "web"})
          r-mixed-ko (api/check-snapshot proj-vol-mixed html-outer {:source-id "web" :kernel-only? true})
          r-sup (api/check-snapshot proj-stat-suppressed html-outer {:source-id "web"})]
      (is (result/ok? r-mixed) (pr-str r-mixed))
      (is (= :outer_churn_only (get-in r-mixed [:value :verdict])))
      (is (= :report (get-in r-mixed [:value :outer_churn])))
      (is (true? (get-in r-mixed [:value :should_update])))
      (is (= :report (get-in r-mixed-ko [:value :outer_churn])))
      (is (false? (get-in r-mixed-ko [:value :should_update])))
      (is (result/ok? r-sup) (pr-str r-sup))
      (is (= :outer_churn_only (get-in r-sup [:value :verdict])))
      (is (= :suppress (get-in r-sup [:value :outer_churn])))
      (is (false? (get-in r-sup [:value :should_update]))))))

(deftest snapshot-check-privacy-redaction-and-errors-test
  (let [html-v1 "<html><body><article id=\"a\"><p>Top secret launch code 9999.</p></article></body></html>"
        html-v2 "<html><body><article id=\"a\"><p>Top secret launch code 8888.</p></article></body></html>"
        cont {:kind :html_element :selector "article#a"}
        span {:exact "Top secret launch code 9999." :match_mode :rendered_text}
        hashes (pin-hashes html-v1 cont span)
        priv-proj {:sources {:schema_version 1
                             :sources {"priv" {:path "private/secret-notes.html"
                                               :profile "volatile-web"
                                               :witness {:witness_id "w-priv"
                                                         :kind :web_doc
                                                         :url "https://internal.example.org/s"
                                                         :private true}}}}
                   :citations {:schema_version 1
                               :citations [{:source_id "priv"
                                            :mode :cite
                                            :container cont
                                            :span span
                                            :hashes hashes}]}}]
    (testing "redacts private paths and diffs by default and reveals them with :show-private true"
      (let [redacted (api/check-snapshot priv-proj html-v2 {:source-id "priv"})
            unredacted (api/check-snapshot priv-proj html-v2 {:source-id "priv" :show-private true})
            s-redacted (pr-str (:value redacted))]
        (is (result/ok? redacted) (pr-str redacted))
        (is (= "[redacted-local-file]" (get-in redacted [:value :path])))
        (is (= "[redacted-excerpt]" (get-in redacted [:value :results 0 :diff :diff])))
        (is (not (string/includes? s-redacted "secret-notes.html")))
        (is (not (string/includes? s-redacted "launch code")))
        (is (= "private/secret-notes.html" (get-in unredacted [:value :path])))
        (is (string/includes? (get-in unredacted [:value :results 0 :diff :diff]) "8888"))))

    (testing "returns structured error on unknown source_id"
      (let [res (snapshot/check-snapshot {:sources {} :citations []} html-v1 {:source-id "nope"})]
        (is (result/err? res))
        (is (= :snapshot/unknown-source (-> res :errors first :code)))))))

(defspec snapshot-check-verdict-soundness-property 50
  (prop/for-all [edit-kind (gen/elements [:identical :outer :inner])
                 outer-churn (gen/elements [:report :suppress])
                 kernel-only? gen/boolean
                 noise (gen/not-empty gen/string-alphanumeric)]
                (let [html-v1 "<html><body><header>H1</header><article id=\"a\"><p>Stable prose.</p><p>Quote.</p></article></body></html>"
                      cand (case edit-kind
                             :identical html-v1
                             :outer (string/replace html-v1 "H1" (str "H-" noise))
                             :inner (string/replace html-v1 "Stable prose." (str "Edited " noise ".")))
                      cont {:kind :html_element :selector "article#a"}
                      span {:exact "Quote." :match_mode :rendered_text}
                      hashes (pin-hashes html-v1 cont span)
                      proj {:sources {:schema_version 1
                                      :sources {"web" {:path "p.html"
                                                       :check_policy {:outer_churn outer-churn}
                                                       :snapshot {:sha256 (:file_sha256 hashes)}
                                                       :witness {:witness_id "w1"
                                                                 :kind :web_doc
                                                                 :url "https://example.org"}}}}
                            :citations {:schema_version 1
                                        :citations [{:source_id "web"
                                                     :mode :cite
                                                     :container cont
                                                     :span span
                                                     :hashes hashes}]}}
                      res (api/check-snapshot proj cand {:source-id "web" :kernel-only? kernel-only?})
                      rep (:value res)]
                  (and (result/ok? res)
                       (result/ok? (schema/validate :citena/SnapshotCheckReport rep))
                       (case edit-kind
                         :identical (and (= :identical (:verdict rep))
                                         (false? (:should_update rep))
                                         (= 0 (get-in rep [:stats :files_parsed])))
                         :outer (and (= :outer_churn_only (:verdict rep))
                                     (true? (:raw_changed rep))
                                     (false? (:kernel_changed rep))
                                     (= (and (not kernel-only?) (= :report outer-churn))
                                        (:should_update rep))
                                     (= 1 (get-in rep [:stats :files_parsed])))
                         :inner (and (= :kernel_changed (:verdict rep))
                                     (true? (:raw_changed rep))
                                     (true? (:kernel_changed rep))
                                     (true? (:should_update rep))))))))

(deftest extract-excerpt-lines-and-container-test
  (let [upstream (str "# Config Module\n"
                      "\n"
                      "## Public Options\n"
                      "\n"
                      "Use enable = true for reproducible builds.\n"
                      "\n"
                      "## Secret Fixture\n"
                      "\n"
                      "PRIVATE_SAMPLE_KEY=DO_NOT_COMMIT_ME\n")]
    (testing "line-range excerpt extracts exact lines, excludes sensitive region, and normalizes CRLF"
      (let [crlf-upstream (string/replace upstream "\n" "\r\n")
            lf-res (snapshot/extract-excerpt upstream {:mode :excerpt :excerpt {:lines [3 5]}})
            crlf-res (snapshot/extract-excerpt crlf-upstream {:mode :excerpt :excerpt {:lines [3 5]}})]
        (is (result/ok? lf-res) (pr-str lf-res))
        (is (result/ok? crlf-res) (pr-str crlf-res))
        (is (= "## Public Options\n\nUse enable = true for reproducible builds.\n"
               (:text (:value lf-res))))
        (is (not (string/includes? (:text (:value lf-res)) "PRIVATE_SAMPLE_KEY")))
        (is (= (:sha256 (:value lf-res)) (:sha256 (:value crlf-res))))
        (is (= (hash/sha256-string upstream) (:upstream_sha256 (:value lf-res))))
        (is (not= (:upstream_sha256 (:value lf-res)) (:upstream_sha256 (:value crlf-res))))))

    (testing "out-of-bounds line range fails closed"
      (let [oob (snapshot/extract-excerpt upstream {:mode :excerpt :excerpt {:lines [1 99]}})]
        (is (result/err? oob))
        (is (= :snapshot/excerpt-out-of-bounds (-> oob :errors first :code)))))

    (testing "structural container excerpt extracts only the cited section"
      (let [res (snapshot/extract-excerpt upstream
                                          {:mode :excerpt
                                           :excerpt {:container {:kind :heading_section
                                                                 :heading_path ["config-module" "public-options"]}}})]
        (is (result/ok? res) (pr-str res))
        (is (string/includes? (:text (:value res)) "Use enable = true for reproducible builds."))
        (is (not (string/includes? (:text (:value res)) "PRIVATE_SAMPLE_KEY")))))

    (testing "check-snapshot slices full-file candidates according to snapshot.excerpt before comparing"
      (let [ex (:value (snapshot/extract-excerpt upstream {:mode :excerpt :excerpt {:lines [3 5]}}))
            cont {:kind :heading_section :heading_path ["public-options"]}
            span {:exact "enable = true" :match_mode :raw_markdown}
            hashes (pin-hashes (:text ex) cont span)
            proj {:sources {:schema_version 1
                            :sources {"mod" {:path "mod.md"
                                             :snapshot {:sha256 (:sha256 ex)
                                                        :mode :excerpt
                                                        :excerpt {:lines [3 5]}
                                                        :upstream_sha256 (:upstream_sha256 ex)}
                                             :witness {:witness_id "w-mod"
                                                       :kind :web_doc
                                                       :url "https://example.org/mod.md"}}}}
                  :citations {:schema_version 1
                              :citations [{:source_id "mod"
                                           :mode :cite
                                           :container cont
                                           :span span
                                           :hashes hashes}]}}
            outside-changed (string/replace upstream "DO_NOT_COMMIT_ME" "ROTATED_OUTSIDE_SECRET")
            inside-changed (string/replace upstream "enable = true" "enable = false")
            r-outside (api/check-snapshot proj outside-changed {:source-id "mod"})
            r-inside (api/check-snapshot proj inside-changed {:source-id "mod"})]
        (is (result/ok? r-outside) (pr-str r-outside))
        (is (= :identical (:verdict (:value r-outside))))
        (is (false? (:should_update (:value r-outside))))
        (is (result/ok? r-inside) (pr-str r-inside))
        (is (= :kernel_changed (:verdict (:value r-inside))))
        (is (true? (:should_update (:value r-inside))))))))

(deftest snapshot-check-ancestry-and-track-ref-test
  (let [doc-v1 "# Guide\n\nPin stable behavior here.\n"
        doc-v2 "# Guide\n\nUpdated behavior after upstream commit.\n"
        cont {:kind :heading_section :heading_path ["Guide"]}
        span {:exact "Pin stable behavior here." :match_mode :raw_markdown}
        hashes (pin-hashes doc-v1 cont span)
        witness {:witness_id "w-tracked"
                 :kind :vcs_file
                 :vcs "git"
                 :repo "https://example.org/org/repo.git"
                 :rev "0123456789abcdef"
                 :path "docs/guide.md"
                 :track_ref "refs/heads/main"}
        proj {:sources {:schema_version 1
                        :sources {"git-guide" {:path "docs/guide.md"
                                               :snapshot {:sha256 (:file_sha256 hashes)}
                                               :witness witness}}}
              :citations {:schema_version 1
                          :citations [{:source_id "git-guide"
                                       :mode :cite
                                       :container cont
                                       :span span
                                       :hashes hashes}]}}]
    (testing "fast_forward and non_fast_forward transitions surface ancestry provenance without mutating witness"
      (doseq [status [:fast_forward :non_fast_forward :unrelated :unknown]]
        (let [res (api/check-snapshot proj doc-v2
                                      {:source-id "git-guide"
                                       :observed-rev "fedcba9876543210"
                                       :ancestry-status status})
              rep (:value res)]
          (is (result/ok? res) (pr-str res))
          (is (result/ok? (schema/validate :citena/SnapshotCheckReport rep)))
          (is (= :kernel_changed (:verdict rep)))
          (is (= status (:ancestry_status rep)))
          (is (= "0123456789abcdef" (:previous_rev rep)))
          (is (= "fedcba9876543210" (:observed_rev rep)))
          (is (= "0123456789abcdef" (get-in proj [:sources :sources "git-guide" :witness :rev])))
          (is (= "refs/heads/main" (get-in proj [:sources :sources "git-guide" :witness :track_ref])))
          (is (not (contains? (:witness rep) :ancestry_status))))))

    (testing "explicit :previous-rev overrides witness.rev and invalid ancestry_status fails closed"
      (let [res-override (api/check-snapshot proj doc-v1
                                             {:source-id "git-guide"
                                              :previous-rev "1111111111111111"
                                              :observed-rev "2222222222222222"
                                              :ancestry-status :fast_forward})
            res-bad (api/check-snapshot proj doc-v2
                                        {:source-id "git-guide"
                                         :observed-rev "fedcba9876543210"
                                         :ancestry-status :rebased})]
        (is (result/ok? res-override) (pr-str res-override))
        (is (= :identical (get-in res-override [:value :verdict])))
        (is (= "1111111111111111" (get-in res-override [:value :previous_rev])))
        (is (= "2222222222222222" (get-in res-override [:value :observed_rev])))
        (is (= :fast_forward (get-in res-override [:value :ancestry_status])))
        (is (result/err? res-bad))
        (is (= :schema/invalid (-> res-bad :errors first :code)))))))

(defspec extract-excerpt-line-range-deterministic-prop 40
  (prop/for-all [lines (gen/vector (gen/not-empty gen/string-alphanumeric) 3 10)
                 start-idx (gen/choose 1 3)]
                (let [end-idx (min (count lines) (+ start-idx 2))
                      doc (str (string/join "\n" lines) "\n")
                      spec {:mode :excerpt :excerpt {:lines [start-idx end-idx]}}
                      r1 (snapshot/extract-excerpt doc spec)
                      r2 (snapshot/extract-excerpt doc spec)]
                  (and (result/ok? r1)
                       (= (:sha256 (:value r1)) (:sha256 (:value r2)))
                       (= (:text (:value r1))
                          (str (string/join "\n" (subvec (vec lines) (dec start-idx) end-idx)) "\n"))))))

(deftest structured-thread-snapshot-check-and-drift-test
  (let [base-pr {:state "open"
                 :labels [{:name "spec"}]
                 :draft false
                 :updated_at "2026-04-01T12:00:00Z"
                 :reactions {:total_count 1 :+1 1}
                 :viewer_did_author false
                 :body "# RFC\n\nAdopt canonical thread snapshots.\n"
                 :comments [{:id 1001
                             :user {:login "alice"}
                             :created_at "2026-04-01T12:10:00Z"
                             :updated_at "2026-04-01T12:10:00Z"
                             :reactions {:total_count 0}
                             :body "LGTM."}]}
        v1-raw (json/generate-string base-pr)
        v1-sha (hash/sha256-string v1-raw)
        v1-norm (:value (provider/normalize-thread-snapshot v1-raw))
        outer-churn-raw (json/generate-string
                         (-> base-pr
                             (assoc :updated_at "2026-04-03T09:00:00Z"
                                    :reactions {:total_count 25 :rocket 25}
                                    :viewer_did_author true)
                             (assoc-in [:comments 0 :reactions] {:total_count 9})
                             (assoc-in [:comments 0 :updated_at] "2026-04-03T09:00:00Z")))
        closed-raw (json/generate-string
                    (assoc base-pr :state "closed" :state_reason "completed"))
        merged-raw (json/generate-string
                    (assoc base-pr :state "closed" :merged_at "2026-04-02T16:00:00Z"))
        appended-comment-raw (json/generate-string
                              (update base-pr :comments conj
                                      {:id 1002
                                       :user {:login "bob"}
                                       :created_at "2026-04-02T17:00:00Z"
                                       :body "Follow-up caveat added."}))
        edited-body-raw (json/generate-string
                         (assoc base-pr :body "# RFC\n\nAdopt canonical thread snapshots v2.\n"))]
    (testing "zero-citation check-snapshot on github_pr classifies reactions/updated_at as outer_churn_only and state/merge/comments/body as kernel_changed"
      (let [proj {:sources {:schema_version 1
                            :sources {"pr-99" {:path "snapshots/pr-99.json"
                                               :snapshot {:sha256 v1-sha}
                                               :profile "volatile-web"
                                               :witness {:witness_id "w-pr-99"
                                                         :kind :change_request
                                                         :provider "github_pr"
                                                         :repo "example/repo"
                                                         :number 99}}}}
                  :citations {:schema_version 1
                              :citations []}}
            store {"pr-99" {"snapshots/pr-99.json" v1-raw}}
            r-same (api/check-snapshot proj v1-raw {:source-id "pr-99" :source-store store})
            r-churn (api/check-snapshot proj outer-churn-raw {:source-id "pr-99" :source-store store})
            r-closed (api/check-snapshot proj closed-raw {:source-id "pr-99" :source-store store})
            r-merged (api/check-snapshot proj merged-raw {:source-id "pr-99" :source-store store})
            r-comment (api/check-snapshot proj appended-comment-raw {:source-id "pr-99" :source-store store})
            r-body (api/check-snapshot proj edited-body-raw {:source-id "pr-99" :source-store store})]
        (is (= :identical (:verdict (:value r-same))))
        (is (= :outer_churn_only (:verdict (:value r-churn))))
        (is (true? (:raw_changed (:value r-churn))))
        (is (false? (:kernel_changed (:value r-churn))))
        (is (false? (:should_update (:value r-churn))))
        (doseq [[label r] [["closed" r-closed]
                           ["merged" r-merged]
                           ["appended-comment" r-comment]
                           ["edited-body" r-body]]]
          (is (result/ok? r) label)
          (is (= :kernel_changed (:verdict (:value r))) label)
          (is (true? (:kernel_changed (:value r))) label)
          (is (true? (:should_update (:value r))) label))))

    (testing "cited thread snapshot preserves /body and /comments/0/body anchoring while suppressing volatile churn"
      (let [root-cont {:kind :json_pointer :pointer ""}
            root-span {:exact "\"state\":\"open\"" :match_mode :raw_markdown}
            root-hashes (pin-hashes (:bytes v1-norm) root-cont root-span)
            comment-cont {:kind :json_pointer :pointer "/comments/0/body"}
            comment-span {:exact "LGTM." :match_mode :rendered_text}
            comment-hashes (pin-hashes (:bytes v1-norm) comment-cont comment-span)
            proj {:sources {:schema_version 1
                            :sources {"pr-99" {:path "snapshots/pr-99.json"
                                               :snapshot {:sha256 v1-sha}
                                               :profile "volatile-web"
                                               :witness {:witness_id "w-pr-99"
                                                         :kind :change_request
                                                         :provider "github_pr"
                                                         :repo "example/repo"
                                                         :number 99}}}}
                  :citations {:schema_version 1
                              :citations [{:source_id "pr-99"
                                           :mode :cite
                                           :container root-cont
                                           :span root-span
                                           :hashes root-hashes}
                                          {:source_id "pr-99"
                                           :mode :cite
                                           :container comment-cont
                                           :span comment-span
                                           :hashes comment-hashes}]}}
            r-churn (api/check-snapshot proj outer-churn-raw {:source-id "pr-99"})
            r-comment (api/check-snapshot proj appended-comment-raw {:source-id "pr-99"})
            r-merged (api/check-snapshot proj merged-raw {:source-id "pr-99"})]
        (is (= :outer_churn_only (:verdict (:value r-churn))))
        (is (false? (:should_update (:value r-churn))))
        (is (= :kernel_changed (:verdict (:value r-comment))))
        (is (= :kernel_changed (:verdict (:value r-merged))))))

    (testing "declarative non-GitHub forge (GitLab) thread_snapshot provider works via YAML overrides"
      (let [gl-providers {:gitlab_mr {:witness_kind :change_request
                                      :format :json
                                      :projection {:kind :thread_snapshot
                                                   :pointer "/description"
                                                   :inner_format :markdown}
                                      :presentation_url_template "https://gitlab.example.org/{repo}/-/merge_requests/{number}"
                                      :snapshot_backed true
                                      :code_ref_target false
                                      :conditional_http true}}
            gl-v1 (json/generate-string
                   {:state "opened"
                    :labels ["backend"]
                    :updated_at "2026-04-01T10:00:00Z"
                    :description "GitLab MR body"
                    :comments [{:id "note_10"
                                :author {:username "carol"}
                                :created_at "2026-04-01T11:00:00Z"
                                :body "Initial review."}]})
            gl-churn (json/generate-string
                      {:state "opened"
                       :labels ["backend"]
                       :updated_at "2026-04-04T10:00:00Z"
                       :reactions {:thumbsup 5}
                       :description "GitLab MR body"
                       :comments [{:id "note_10"
                                   :author {:username "carol"}
                                   :created_at "2026-04-01T11:00:00Z"
                                   :body "Initial review."}]})
            gl-merged (json/generate-string
                       {:state "merged"
                        :labels ["backend"]
                        :merged_at "2026-04-04T12:00:00Z"
                        :description "GitLab MR body"
                        :comments [{:id "note_10"
                                    :author {:username "carol"}
                                    :created_at "2026-04-01T11:00:00Z"
                                    :body "Initial review."}]})
            proj {:sources {:schema_version 1
                            :sources {"gl-mr" {:path "snapshots/gl-mr.json"
                                               :snapshot {:sha256 (hash/sha256-string gl-v1)}
                                               :profile "volatile-web"
                                               :witness {:witness_id "w-gl-mr"
                                                         :kind :change_request
                                                         :provider "gitlab_mr"
                                                         :repo "team/app"
                                                         :number 17}}}}
                  :citations {:schema_version 1 :citations []}}
            store {"gl-mr" {"snapshots/gl-mr.json" gl-v1}}
            r-churn (api/check-snapshot proj gl-churn {:source-id "gl-mr"
                                                       :source-store store
                                                       :providers gl-providers})
            r-merged (api/check-snapshot proj gl-merged {:source-id "gl-mr"
                                                         :source-store store
                                                         :providers gl-providers})]
        (is (= :outer_churn_only (:verdict (:value r-churn))))
        (is (= :kernel_changed (:verdict (:value r-merged))))))))
