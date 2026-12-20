(ns citena.pin-test
  (:require
   [citena.anchor :as anchor]
   [citena.api :as api]
   [citena.drift :as drift]
   [citena.hash :as hash]
   [citena.pin :as pin]
   [citena.recovery :as recovery]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.yaml :as yaml]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]))

(def ^:private sample-md
  (str "# Overview\n\n"
       "First paragraph with repeat word alpha and alpha.\n\n"
       "## Flags\n\n"
       "| Flag | Supported |\n"
       "| --- | --- |\n"
       "| `--strict` | yes |\n"
       "| `--format` | yes |\n"))

(def ^:private sample-html
  (str "<!doctype html><html><body>"
       "<nav>Top nav</nav>"
       "<article class=\"entry\">"
       "<div class=\"copy-button\">Copy</div>"
       "<p>First paragraph of the multi-block quote.</p>"
       "<p>Second paragraph completes the thought.</p>"
       "<time class=\"updated\">Updated 1m ago</time>"
       "</article>"
       "<article class=\"entry\"><p>Secondary entry.</p></article>"
       "</body></html>"))

(def ^:private sample-cli
  (str "feature      stage   enabled\n"
       "shell_tool   stable  true\n"
       "hooks_v2     beta    false\n"))

(deftest inspect-source-modes-test
  (testing "lists addressable Markdown AST containers with previews and digests"
    (let [res (api/inspect-source sample-md {:list-containers? true})]
      (is (result/ok? res))
      (let [v (:value res)]
        (is (= :markdown_document (:mode v)))
        (is (= (hash/sha256-string sample-md) (:file_sha256 v)))
        (is (= (:file_sha256 v) (:snapshot_sha256 v)))
        (is (some #(= :heading_section (:kind %)) (:containers v)))
        (is (some #(= :table (:kind %)) (:containers v))))))

  (testing "lists matched html_element occurrences with per-selector exclude match counts"
    (let [res (api/inspect-source
               sample-html
               {:list-containers? true
                :container {:kind :html_element
                            :selector "article.entry"
                            :exclude [".copy-button" ".updated" ".nonexistent"]}})]
      (is (result/ok? res))
      (let [v (:value res)
            occ1 (first (:occurrences v))]
        (is (= :html_element (:mode v)))
        (is (= 2 (:match_count v)))
        (is (= 1 (:occurrence occ1)))
        (is (true? (:valid occ1)))
        (is (= [{:selector ".copy-button" :matches 1}
                {:selector ".updated" :matches 1}
                {:selector ".nonexistent" :matches 0}]
               (:exclude_counts occ1)))
        (is (= "First paragraph of the multi-block quote.\n\nSecond paragraph completes the thought."
               (:rendered_text occ1))))))

  (testing "previews projected local_cli output_scope slices"
    (let [res (api/inspect-source
               sample-cli
               {:preview? true
                :output_scope {:kind :columns
                               :delimiter :whitespace
                               :header_row true
                               :columns ["feature" "stage"]
                               :key_column "feature"
                               :row_key "shell_tool"
                               :join :space}})]
      (is (result/ok? res))
      (let [v (:value res)]
        (is (= :output_scope (:mode v)))
        (is (= "shell_tool stable" (:kernel_text v)))
        (is (= (hash/sha256-string "shell_tool stable") (:quote_sha256 v)))))))

(deftest pin-all-supported-modes-validate-and-roundtrip-fresh-test
  (testing "Markdown AST container pin"
    (let [res (api/pin sample-md
                       {:source_id "src-md"
                        :path "docs/guide.md"
                        :container {:kind :heading_section :heading_path ["Overview"]}
                        :span {:exact "First paragraph" :match_mode :raw_markdown}})]
      (is (result/ok? res))
      (let [{:keys [citation resolved snapshot_sha256]} (:value res)]
        (is (result/ok? (schema/validate :citena/Citation citation)))
        (is (= :fresh (:verified_status resolved)))
        (is (= (hash/sha256-string sample-md) snapshot_sha256))
        (is (= :fresh (:status (drift/evaluate-citation citation nil (fn [_ _ _] sample-md) {:strict? true})))))))

  (testing "Raw HTML html_element + exclude multi-<p> quote pin"
    (let [res (api/pin sample-html
                       {:source_id "src-html"
                        :path "snapshots/page.html"
                        :container {:kind :html_element
                                    :selector "article.entry"
                                    :exclude [".copy-button" ".updated"]
                                    :occurrence 1}
                        :span {:exact "First paragraph of the multi-block quote.\n\nSecond paragraph completes the thought."}})]
      (is (result/ok? res))
      (let [{:keys [citation inspect]} (:value res)]
        (is (result/ok? (schema/validate :citena/Citation citation)))
        (is (= :rendered_text (get-in citation [:span :match_mode])))
        (is (= [{:selector ".copy-button" :matches 1}
                {:selector ".updated" :matches 1}]
               (:exclude_counts inspect)))
        (is (= :fresh (:status (drift/evaluate-citation citation nil (fn [_ _ _] sample-html) {:strict? true})))))))

  (testing "local_cli output_scope pin (without span)"
    (let [res (api/pin sample-cli
                       {:source_id "src-cli"
                        :path "snapshots/features.txt"
                        :output_scope {:kind :columns
                                       :delimiter :whitespace
                                       :header_row true
                                       :columns ["feature" "stage"]
                                       :key_column "feature"
                                       :row_key "hooks_v2"}})]
      (is (result/ok? res))
      (let [{:keys [citation resolved]} (:value res)]
        (is (result/ok? (schema/validate :citena/Citation citation)))
        (is (= "hooks_v2 beta" (:quote resolved)))
        (is (= :fresh (:status (drift/evaluate-citation citation nil (fn [_ _ _] sample-cli) {:strict? true})))))))

  (testing "Whole-file anchor pin"
    (let [toml "[core]\nmode = \"strict\"\n"
          res (api/pin toml
                       {:source_id "src-toml"
                        :path "config.toml"
                        :span {:start "[core]" :end "mode = \"strict\"" :match_mode :raw_markdown}})]
      (is (result/ok? res))
      (let [cit (:citation (:value res))]
        (is (not (contains? (:hashes cit) :container_exact_sha256)))
        (is (result/ok? (schema/validate :citena/Citation cit)))
        (is (= :fresh (:status (drift/evaluate-citation cit nil (fn [_ _ _] toml) {:strict? true})))))))

  (testing "mode: absence pin over exhaustive catalog table"
    (let [res (api/pin sample-md
                       {:source_id "src-catalog"
                        :path "docs/flags.md"
                        :mode :absence
                        :verification_status :unsupported
                        :container {:kind :table :heading_path ["overview" "flags"] :index 0}})]
      (is (result/ok? res))
      (let [cit (:citation (:value res))]
        (is (= :absence (:mode cit)))
        (is (result/ok? (schema/validate :citena/Citation cit)))
        (is (= :fresh (:status (drift/evaluate-citation cit nil (fn [_ _ _] sample-md) {:strict? true})))))))

  (testing "mode: absence with --match-mode only synthesizes whole-container exact span in requested match_mode"
    (let [res (api/pin sample-md
                       {:source_id "src-catalog"
                        :path "docs/flags.md"
                        :mode :absence
                        :verification_status :unsupported
                        :container {:kind :table :heading_path ["overview" "flags"] :index 0}
                        :span {:match_mode :rendered_text}})]
      (is (result/ok? res))
      (let [cit (:citation (:value res))]
        (is (= :absence (:mode cit)))
        (is (= :rendered_text (get-in cit [:span :match_mode])))
        (is (= "Flag | Supported\n--strict | yes\n--format | yes" (get-in cit [:span :exact])))
        (is (result/ok? (schema/validate :citena/Citation cit)))
        (is (= :fresh (:status (drift/evaluate-citation cit nil (fn [_ _ _] sample-md) {:strict? true})))))))

  (testing "string-valued spec inputs decode via citena.schema/decode and preserve exact error codes"
    (let [ok-html (api/pin sample-html
                           {:source_id "src-html"
                            :mode "cite"
                            :container {:kind "html_element"
                                        :selector "article.entry"
                                        :exclude '(".copy-button" ".updated")
                                        :occurrence 1}
                            :span {:exact "First paragraph of the multi-block quote."
                                   :match_mode "rendered_text"
                                   :prefix nil
                                   :suffix nil}})
          ok-cli (api/pin sample-cli
                          {:source_id "src-cli"
                           :output_scope {:kind "columns"
                                          :delimiter "whitespace"
                                          :header_row true
                                          :columns ["feature" "stage"]
                                          :key_column "feature"
                                          :row_key "shell_tool"
                                          :join "space"}})
          bad-mode (api/pin sample-md {:source_id "src-md" :mode "bogus" :span {:exact "First"}})
          bad-mm (api/pin sample-md {:source_id "src-md" :span {:exact "First" :match_mode "bogus"}})]
      (is (result/ok? ok-html))
      (is (= :rendered_text (get-in ok-html [:value :citation :span :match_mode])))
      (is (vector? (get-in ok-html [:value :citation :container :exclude])))
      (is (result/ok? ok-cli))
      (is (= "shell_tool stable" (get-in ok-cli [:value :resolved :quote])))
      (is (result/err? bad-mode))
      (is (= :pin/invalid-mode (-> bad-mode :errors first :code)))
      (is (result/err? bad-mm))
      (is (= :anchor/invalid-match-mode (-> bad-mm :errors first :code))))))

(deftest ambiguity-diagnostics-and-auto-borders-test
  (let [text "prefixA 🚀 target 🚀 suffixA and prefixB 🔥 target 🔥 suffixB"]
    (testing "ambiguous span without occurrence fails closed with exact candidate diagnostics"
      (let [res (api/pin text
                         {:source_id "src-amb"
                          :span {:exact "target" :match_mode :raw_markdown}})]
        (is (result/err? res))
        (let [err (first (:errors res))
              cands (:candidates err)]
          (is (= :anchor/ambiguous-span (:code err)))
          (is (= 2 (count cands)))
          (is (= [1 2] (mapv :occurrence cands)))
          (is (every? #(and (int? (:start %)) (int? (:end %))
                            (string? (:prefix %)) (string? (:suffix %)))
                      cands)))))

    (testing "auto-borders without occurrence fails closed"
      (let [res (api/pin text
                         {:source_id "src-amb"
                          :auto-borders true
                          :span {:exact "target" :match_mode :raw_markdown}})]
        (is (result/err? res))
        (is (= :pin/invalid-auto-borders (-> res :errors first :code)))))

    (testing "occurrence + auto-borders derives minimal surrogate-safe prefix/suffix without occurrence"
      (let [res (api/pin text
                         {:source_id "src-amb"
                          :auto-borders true
                          :span {:exact "target" :occurrence 2 :match_mode :raw_markdown}})]
        (is (result/ok? res))
        (let [cit (:citation (:value res))
              span (:span cit)]
          (is (nil? (:occurrence span)))
          (is (or (some? (:prefix span)) (some? (:suffix span))))
          ;; Verify derived borders never split surrogate pairs
          (doseq [b (remove nil? [(:prefix span) (:suffix span)])]
            (is (not (Character/isHighSurrogate (.charAt ^String b (dec (.length ^String b))))))
            (is (not (Character/isLowSurrogate (.charAt ^String b 0)))))
          (is (= :fresh (:status (drift/evaluate-citation cit nil (fn [_ _ _] text) {:strict? true})))))))

    (testing "fails closed when no unique border can distinguish occurrence within max steps"
      (let [indistinguishable (str (apply str (repeat 20 "a")) "X" (apply str (repeat 20 "a"))
                                   "|"
                                   (apply str (repeat 20 "a")) "X" (apply str (repeat 20 "a")))
            res (pin/derive-auto-borders indistinguishable
                                         {:exact "X" :occurrence 2 :match_mode :raw_markdown}
                                         {:max-auto-border-steps 5})]
        (is (result/err? res))
        (is (= :pin/auto-borders-ambiguous (-> res :errors first :code)))))))

(defspec pinned-citations-roundtrip-yaml-schema-and-fresh-drift 35
  (prop/for-all [title (gen/not-empty gen/string-alphanumeric)
                 p1 (gen/not-empty gen/string-alphanumeric)
                 p2 (gen/not-empty gen/string-alphanumeric)
                 noise (gen/not-empty gen/string-alphanumeric)]
                (let [html-doc (str "<html><body><article id=\"a\"><div class=\"copy\">" noise "</div>"
                                    "<h2>" title "</h2>"
                                    "<p>Lead " p1 " end.</p>"
                                    "<p>Next " p2 " tail.</p>"
                                    "</article></body></html>")
                      quote-str (str "Lead " p1 " end.\n\nNext " p2 " tail.")
                      pin-res (api/pin html-doc
                                       {:source_id "src-prop"
                                        :path "snap.html"
                                        :container {:kind :html_element
                                                    :selector "article#a"
                                                    :exclude [".copy"]}
                                        :span {:exact quote-str}})
                      emitted (when (result/ok? pin-res)
                                (yaml/emit-string (:citation (:value pin-res))))
                      reparsed (when (and emitted (result/ok? emitted))
                                 (yaml/parse-string (:value emitted)))
                      decoded (when (and reparsed (result/ok? reparsed))
                                (schema/decode :citena/Citation (:value reparsed)))
                      validated (when decoded (schema/validate :citena/Citation decoded))
                      evaled (when (and validated (result/ok? validated))
                               (drift/evaluate-citation (:value validated)
                                                        nil
                                                        (fn [_ _ _] html-doc)
                                                        {:strict? true}))]
                  (and (result/ok? pin-res)
                       (result/ok? emitted)
                       (result/ok? reparsed)
                       (result/ok? validated)
                       (= (:citation (:value pin-res)) (:value validated))
                       (= :fresh (:status evaled))
                       (= :unchanged (:reason evaled))))))

(deftest pin-with-sources-catalog-policy-parity-test
  (let [html-doc (str "<!doctype html><html><body>"
                      "<header>Date: 2026-12-20</header>"
                      "<article id=\"spec\">"
                      "<nav class=\"toc\">TOC</nav>"
                      "<div class=\"copy-button\">Copy</div>"
                      "<div class=\"currency-toggle\">USD</div>"
                      "<p>Context limit is 200k tokens.</p>"
                      "<time class=\"updated\">1m ago</time>"
                      "</article></body></html>")
        html-drifted (string/replace html-doc "200k tokens" "256k tokens")
        sources-catalog {:schema_version 1
                         :profiles {"docs-site" {:extends "volatile-web"
                                                 :html_exclude ["nav.toc" ".copy-button" "time.updated"]}}
                         :sources {"web-spec" {:path "snapshots/spec.html"
                                               :profile "docs-site"
                                               :witness {:witness_id "w-web-spec"
                                                         :kind :web_doc
                                                         :url "https://example.org/spec"
                                                         :snapshot_sha256 (str "sha256:" (apply str (repeat 64 "0")))}}}}]
    (testing "inspect-source previews inherited site exclusions plus local --exclude"
      (let [insp (api/inspect-source html-doc
                                     {:sources-catalog sources-catalog
                                      :source-id "web-spec"
                                      :preview? true
                                      :container {:kind :html_element
                                                  :selector "article#spec"
                                                  :exclude [".currency-toggle"]}})]
        (is (result/ok? insp) (pr-str insp))
        (is (= ["nav.toc" ".copy-button" "time.updated" ".currency-toggle"]
               (get-in insp [:value :effective_exclude])))
        (is (= "Context limit is 200k tokens."
               (get-in insp [:value :kernel_text])))))

    (testing "pin applies inherited exclusions without duplicating them, verifies :fresh under :full, and matches drift & recovery byte-for-byte"
      (let [pin-res (api/pin html-doc
                             {:source_id "web-spec"
                              :path "snapshots/spec.html"
                              :container {:kind :html_element
                                          :selector "article#spec"
                                          :exclude [".currency-toggle"]}
                              :span {:exact "Context limit is 200k tokens."}}
                             {:sources-catalog sources-catalog})]
        (is (result/ok? pin-res) (pr-str pin-res))
        (let [{:keys [citation resolved inspect snapshot_sha256]} (:value pin-res)
              updated-sources (assoc-in (:sources sources-catalog)
                                        ["web-spec" :witness :snapshot_sha256]
                                        snapshot_sha256)]
          ;; Emitted citation keeps only local .currency-toggle, not site-wide profile exclusions
          (is (= [".currency-toggle"] (get-in citation [:container :exclude])))
          (is (= ["nav.toc" ".copy-button" "time.updated" ".currency-toggle"]
                 (:effective_exclude inspect)))
          (is (= :fresh (:verified_status resolved)))
          ;; Evaluates immediately as :fresh in citena.drift with sources catalog
          (let [drift-rep (drift/evaluate-drift [citation]
                                                {:sources updated-sources
                                                 :profiles (:profiles sources-catalog)
                                                 :strict? true
                                                 :source-store (constantly html-doc)})]
            (is (= :fresh (get-in drift-rep [:results 0 :status])))
            (is (= :unchanged (get-in drift-rep [:results 0 :reason]))))
          ;; Recovery with same policy produces matching container digest when re-anchoring
          (let [rec-res (recovery/propose-candidates html-drifted
                                                     {:path "snapshots/spec.html"
                                                      :container (:container citation)
                                                      :span (:span citation)}
                                                     {:source-entry (get-in sources-catalog [:sources "web-spec"])
                                                      :profiles (:profiles sources-catalog)})
                rec-cand (first (get-in rec-res [:value :candidates]))
                repin-res (api/pin html-drifted
                                   {:source_id "web-spec"
                                    :path "snapshots/spec.html"
                                    :container (:container citation)
                                    :span (:span rec-cand)}
                                   {:sources-catalog sources-catalog})]
            (is (result/ok? rec-res) (pr-str rec-res))
            (is (result/ok? repin-res) (pr-str repin-res))
            (is (= (get-in repin-res [:value :citation :hashes :container_exact_sha256])
                   (get-in rec-cand [:hashes :container_exact_sha256])))))))

    (testing "pin rejects whole-file anchor on volatile-web unless check_policy overrides outer_churn to report (normalizing string check_policy values)"
      (let [bad-res (api/pin html-doc
                             {:source_id "web-spec"
                              :path "snapshots/spec.html"
                              :span {:exact "Context limit is 200k tokens." :match_mode :raw_markdown}}
                             {:sources-catalog sources-catalog})
            ok-res (api/pin html-doc
                            {:source_id "web-spec"
                             :path "snapshots/spec.html"
                             :check_policy {"outer_churn" "report"}
                             :span {:exact "Context limit is 200k tokens." :match_mode :raw_markdown}}
                            {:sources-catalog sources-catalog})]
        (is (result/err? bad-res))
        (is (= :graph/suppress-requires-level2-boundary (-> bad-res :errors first :code)))
        (is (result/ok? ok-res) (pr-str ok-res))
        (is (= {:outer_churn :report} (get-in ok-res [:value :citation :check_policy])))))))

(deftest pin-and-recovery-ignore-spans-parity-test
  (let [html-v1 (str "<html><body><header>Banner v1</header>"
                     "<article id=\"limits\"><p>Context limit is 200k tokens (page rendered 2026-12-20 15:04 UTC).</p></article>"
                     "</body></html>")
        html-v2 (str "<html><body><header>Banner v2</header>"
                     "<article id=\"limits\"><p>Context limit is 200k tokens (page rendered 2026-12-21 08:15 UTC).</p></article>"
                     "</body></html>")
        html-drifted (str "<html><body><header>Banner v2</header>"
                          "<article id=\"limits\"><p>Context limit is 250k tokens (page rendered 2026-12-21 08:15 UTC).</p></article>"
                          "</body></html>")
        catalog {:schema_version 1
                 :profiles {"docs-inline" {:extends "volatile-web"
                                           :ignore_spans [{:start "(page rendered "
                                                           :end " UTC)"
                                                           :max_chars 48}]}}
                 :sources {"web-inline" {:path "snapshots/limits.html"
                                         :profile "docs-inline"
                                         :witness {:witness_id "w-inline"
                                                   :kind :web_doc
                                                   :url "https://example.org/limits"}}}}]
    (testing "inspect-source --preview surfaces per-rule ignore_span_counts and [citena:volatile] sentinel"
      (let [insp (pin/inspect-source html-v1
                                     {:sources-catalog catalog
                                      :source-id "web-inline"
                                      :container {:kind :html_element :selector "article#limits"}
                                      :preview? true})]
        (is (result/ok? insp) (pr-str insp))
        (is (= "Context limit is 200k tokens [citena:volatile]." (get-in insp [:value :kernel_text])))
        (is (= [{:start "(page rendered " :end " UTC)" :max_chars 48 :matches 1}]
               (get-in insp [:value :ignore_span_counts])))))

    (testing "pin emits citation verifying immediately as :fresh and staying quiet across volatile timestamp churn"
      (let [pinned (pin/pin html-v1
                            {:source_id "web-inline"
                             :container {:kind :html_element :selector "article#limits"}
                             :span {:exact "Context limit is 200k tokens" :match_mode :rendered_text}}
                            {:sources-catalog catalog})]
        (is (result/ok? pinned) (pr-str pinned))
        (is (= :fresh (get-in pinned [:value :resolved :verified_status])))
        (is (= [{:start "(page rendered " :end " UTC)" :max_chars 48 :matches 1}]
               (get-in pinned [:value :inspect :ignore_span_counts])))
        (is (= "Context limit is 200k tokens [citena:volatile]."
               (get-in pinned [:value :inspect :kernel_text])))
        (let [cit (get-in pinned [:value :citation])
              rep (drift/evaluate-drift [cit]
                                        {:sources (:sources catalog)
                                         :profiles (:profiles catalog)
                                         :strict? true
                                         :fail-on [:quote-drift :ambient-update]
                                         :source-store (constantly html-v2)})
              item (first (:results rep))]
          (is (= :fresh (:status item)))
          (is (= :outer-churn-suppressed (:reason item)))
          (is (true? (:outer_churn_suppressed item)))
          (is (false? (:failed item))))))

    (testing "recovery applies ignore_spans and emits scrubbed hashes matching pin/drift"
      (let [rec (recovery/propose-candidates
                 html-drifted
                 {:path "snapshots/limits.html"
                  :container {:kind :html_element :selector "article#limits"}
                  :span {:exact "Context limit is 200k tokens" :match_mode :rendered_text}}
                 {:profiles (:profiles catalog)
                  :source-entry (get-in catalog [:sources "web-inline"])})
            cand (first (get-in rec [:value :candidates]))
            expected-pin (pin/pin html-drifted
                                  {:source_id "web-inline"
                                   :container {:kind :html_element :selector "article#limits"}
                                   :span {:exact "Context limit is 250k tokens" :match_mode :rendered_text}}
                                  {:sources-catalog catalog})]
        (is (result/ok? rec) (pr-str rec))
        (is (= [{:start "(page rendered " :end " UTC)" :max_chars 48 :matches 1}]
               (:ignore_span_counts cand)))
        (is (= (get-in expected-pin [:value :citation :hashes :container_exact_sha256])
               (get-in cand [:hashes :container_exact_sha256])))))

    (testing "recovery scrubs output_scope before markdown/render-plain-text in rendered_text mode matching anchor"
      (let [cli-doc "Begin\nLimit is **250k** tokens (rendered *2026-12-21* UTC).\nEnd\n"
            scope {:kind :border_section :start "Begin\n" :end "\nEnd"}
            md-ignore [{:start "(rendered *" :end "* UTC)" :max_chars 40}]
            rec (recovery/propose-candidates
                 cli-doc
                 {:path "cli.txt"
                  :output_scope scope
                  :span {:exact "Limit is 200k tokens [citena:volatile]."
                         :match_mode :rendered_text}
                  :check_policy {:ignore_spans md-ignore}}
                 {})
            cand (first (get-in rec [:value :candidates]))
            anchored (anchor/resolve-anchor
                      cli-doc
                      {:output_scope scope
                       :span {:exact "Limit is 250k tokens [citena:volatile]."
                              :match_mode :rendered_text}}
                      {:ignore-spans md-ignore})]
        (is (result/ok? rec) (pr-str rec))
        (is (result/ok? anchored) (pr-str anchored))
        (is (= [{:start "(rendered *" :end "* UTC)" :max_chars 40 :matches 1}]
               (:ignore_span_counts cand)))
        (is (= (get-in anchored [:value :hashes :quote_sha256])
               (get-in cand [:hashes :quote_sha256])))))))

(deftest inspect-source-output-scope-with-list-containers-test
  (let [cli-doc "header\nBEGIN\nalpha beta\nEND\nfooter\n"
        scope {:kind :border_section :start "BEGIN\n" :end "\nEND"}
        res (pin/inspect-source cli-doc {:output_scope scope
                                         :list-containers? true})]
    (is (result/ok? res) (pr-str res))
    (is (= :output_scope (get-in res [:value :mode])))
    (is (= "BEGIN\nalpha beta\nEND" (get-in res [:value :projected_text])))
    (is (= "BEGIN\nalpha beta\nEND" (get-in res [:value :kernel_text])))
    (is (string? (get-in res [:value :quote_sha256])))))
