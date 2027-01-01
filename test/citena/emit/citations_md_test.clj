(ns citena.emit.citations-md-test
  "Unit, golden IR, GFM `<details>` syntax, visible `version_url` snapshot
  link, sentence-per-line, structural Markdown lint, and privacy-redaction
  tests for pure `citena.emit.citations-md`."
  (:require
   [cheshire.core :as json]
   [citena.api :as api]
   [citena.defaults :as defaults]
   [citena.emit :as emit]
   [citena.emit.citations-md :as citations-md]
   [citena.hash :as hash]
   [citena.kernel.anchor :as kernel-anchor]
   [citena.result :as result]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]])
  (:import
   (org.commonmark.ext.gfm.strikethrough StrikethroughExtension)
   (org.commonmark.ext.gfm.tables TableBlock TableRow TablesExtension)
   (org.commonmark.node BulletList Heading Node Paragraph)
   (org.commonmark.parser IncludeSourceSpans Parser)))

(def ^:private path-placeholder
  (:redacted_path_placeholder (defaults/section :privacy)))

(def ^:private excerpt-placeholder
  (:redacted_excerpt_placeholder (defaults/section :privacy)))

;; ---------------------------------------------------------------------------
;; Hermetic CommonMark GFM + sentence-per-line + <details> validators
;; ---------------------------------------------------------------------------

(def ^:private gfm-parser
  (-> (Parser/builder)
      (.extensions [(TablesExtension/create)
                    (StrikethroughExtension/create)])
      (.includeSourceSpans IncludeSourceSpans/BLOCKS_AND_INLINES)
      (.build)))

(defn- walk-ast
  [^Node root]
  (when root
    (cons root
          (loop [c (.getFirstChild root)
                 acc []]
            (if c
              (recur (.getNext c) (into acc (walk-ast c)))
              acc)))))

(defn- ends-sentence-or-hard-break?
  [line]
  (or (string/ends-with? line "  ")
      (string/ends-with? line "\\")
      (let [trimmed (string/replace line #"[\s*_`~)\]'\"”’»]+$" "")]
        (boolean (re-find #"[.!?…]$" trimmed)))))

(defn- sentence-per-line-violations
  "Mirrors `markdown-sentence-per-line`: flags every non-final line of a parsed
  GFM Paragraph node that neither ends a sentence nor ends with a hard break."
  [md]
  (let [lines (string/split-lines md)
        doc (.parse gfm-parser md)]
    (->> (walk-ast doc)
         (filter #(instance? Paragraph %))
         (mapcat (fn [^Paragraph p]
                   (let [spans (.getSourceSpans p)]
                     (when (seq spans)
                       (let [start-idx (.getLineIndex (first spans))
                             end-idx (.getLineIndex (last spans))]
                         (for [idx (range start-idx end-idx)
                               :let [line (nth lines idx "")]
                               :when (not (ends-sentence-or-hard-break? line))]
                           {:line (inc idx) :text line}))))))
         vec)))

(defn- structural-markdown-violations
  "Validates key `rumdl` structural Markdown invariants (`MD001`, `MD004`,
  `MD025`, `MD026`, `MD047`, `MD055`, `MD056`, `MD058`) and GFM `<details>`
  blank-line + HTML `<summary>` rules."
  [md]
  (let [lines (string/split-lines md)
        doc (.parse gfm-parser md)
        nodes (walk-ast doc)
        headings (filter #(instance? Heading %) nodes)
        h1-count (count (filter #(= 1 (.getLevel ^Heading %)) headings))
        md001 (->> (partition 2 1 (map #(.getLevel ^Heading %) headings))
                   (keep (fn [[a b]]
                           (when (> b (inc a))
                             {:rule :MD001 :from a :to b}))))
        md026 (->> headings
                   (keep (fn [^Heading h]
                           (let [idx (.getLineIndex (first (.getSourceSpans h)))
                                 text (nth lines idx "")]
                             (when (re-find #"[.:!?;,]\s*$" text)
                               {:rule :MD026 :line (inc idx) :text text})))))
        md004 (->> nodes
                   (filter #(instance? BulletList %))
                   (keep (fn [^BulletList bl]
                           (when (not= "-" (.getMarker bl))
                             {:rule :MD004 :marker (.getMarker bl)}))))
        tables (filter #(instance? TableBlock %) nodes)
        table-checks
        (mapcat
         (fn [^TableBlock tb]
           (let [spans (.getSourceSpans tb)
                 first-idx (.getLineIndex (first spans))
                 last-idx (.getLineIndex (last spans))
                 before-blank? (or (zero? first-idx)
                                   (string/blank? (nth lines (dec first-idx) "")))
                 after-blank? (or (= (inc last-idx) (count lines))
                                  (string/blank? (nth lines (inc last-idx) "")))
                 pipe-errs (for [i (range first-idx (inc last-idx))
                                 :let [ln (string/trim (nth lines i ""))]
                                 :when (not (and (string/starts-with? ln "|")
                                                 (string/ends-with? ln "|")))]
                             {:rule :MD055 :line (inc i) :text ln})
                 rows (->> (walk-ast tb)
                           (filter #(instance? TableRow %)))
                 col-counts (map (fn [^TableRow r]
                                   (loop [c (.getFirstChild r) n 0]
                                     (if c (recur (.getNext c) (inc n)) n)))
                                 rows)
                 col-err (when (> (count (set col-counts)) 1)
                           [{:rule :MD056 :line (inc first-idx) :counts (vec col-counts)}])]
             (concat
              (when-not before-blank? [{:rule :MD058 :where :before :line (inc first-idx)}])
              (when-not after-blank? [{:rule :MD058 :where :after :line (inc last-idx)}])
              pipe-errs
              col-err)))
         tables)
        details-checks
        (for [[idx line] (map-indexed vector lines)
              :let [t (string/trim line)]
              :when (or (string/starts-with? t "<summary>")
                        (= t "</details>"))
              :let [errs (cond-> []
                           (and (string/starts-with? t "<summary>")
                                (or (string/includes? t "**")
                                    (string/includes? t "`")))
                           (conj {:rule :details/markdown-in-summary :line (inc idx) :text t})

                           (and (string/starts-with? t "<summary>")
                                (not (string/blank? (nth lines (inc idx) ""))))
                           (conj {:rule :details/missing-blank-after-summary :line (inc idx)})

                           (and (= t "</details>")
                                (< (inc idx) (count lines))
                                (not (string/blank? (nth lines (inc idx) ""))))
                           (conj {:rule :details/missing-blank-after-details :line (inc idx)}))]
              err errs]
          err)]
    (vec
     (concat
      (when-not (= 1 h1-count) [{:rule :MD025 :h1-count h1-count}])
      (when-not (and (string/ends-with? md "\n")
                     (not (string/ends-with? md "\n\n")))
        [{:rule :MD047}])
      md001
      md026
      md004
      table-checks
      details-checks))))

(defn- assert-valid-markdown!
  [md]
  (is (empty? (sentence-per-line-violations md))
      (str "Sentence-per-line violations: " (pr-str (sentence-per-line-violations md))))
  (is (empty? (structural-markdown-violations md))
      (str "Structural Markdown violations: " (pr-str (structural-markdown-violations md)))))

;; ---------------------------------------------------------------------------
;; Fixtures
;; ---------------------------------------------------------------------------

(defn- pin-fixture-hashes
  [raw-doc container span]
  (let [res (kernel-anchor/resolve-anchor raw-doc {:container container :span span})]
    (is (result/ok? res) (pr-str res))
    (get-in res [:value :hashes])))

(defn- rich-project-fixture
  []
  (let [rfc-html "<html><body><article><main><p>Section 9.2.1: GET is safe. Clients may retry.</p></main></article></body></html>"
        rfc-container {:kind :css :value "article main"}
        rfc-span {:exact "GET is safe."
                  :prefix "Section 9.2.1: "
                  :suffix " Clients may retry."
                  :match_mode :rendered_text}
        rfc-hashes (pin-fixture-hashes rfc-html rfc-container rfc-span)

        guide-md "# Retries\n\nAlways bound retry budgets.\n\nUse jitter.\n"
        guide-container {:kind :heading_section :heading_path ["retries"]}
        guide-span {:exact "Use jitter." :match_mode :raw_markdown}
        guide-hashes (pin-fixture-hashes guide-md guide-container guide-span)

        web-dated-md "# Style\n\nKeep modules small.\n"
        web-dated-container {:kind :heading_section :heading_path ["style"]}
        web-dated-span {:startSelector {:exact "Keep"}
                        :endSelector {:exact "small."}
                        :match_mode :raw_markdown}
        web-dated-hashes (pin-fixture-hashes web-dated-md web-dated-container web-dated-span)

        priv-md "# Runbook\n\nSecret threshold is 42.\n"
        priv-container {:kind :heading_section :heading_path ["runbook"]}
        priv-span {:exact "Secret threshold is 42." :match_mode :raw_markdown}
        priv-hashes (pin-fixture-hashes priv-md priv-container priv-span)

        sources-catalog
        {:schema_version 1
         :works {"wk-rfc" {:work_id "wk-rfc"
                           :title "HTTP Semantics"
                           :authors ["IETF"]
                           :year 2022
                           :url "https://example.org/rfc9110"}
                 "wk-guide" {:work_id "wk-guide"
                             :title "Reliability Guide"
                             :authors ["Ops Team"]
                             :year 2025}
                 "wk-style" {:work_id "wk-style"
                             :title "Modular Design Notes"
                             :authors ["Design Team"]
                             :year 2024
                             :url "https://example.org/modular-design"}}
         :sources {"src-rfc" {:path "rfc.html"
                              :container rfc-container
                              :span rfc-span
                              :hashes rfc-hashes
                              :witness {:witness_id "w-rfc"
                                        :kind :web_doc
                                        :work_id "wk-rfc"
                                        :url "https://example.org/rfc9110"
                                        :version_url "https://archive.example.org/rfc9110"
                                        :version_date "2026-04-01"}}
                   "src-guide" {:path "guide.md"
                                :container guide-container
                                :span guide-span
                                :hashes guide-hashes
                                :witness {:witness_id "w-guide"
                                          :kind :vcs_file
                                          :work_id "wk-guide"
                                          :rev "0123456789abcdef"
                                          :path "guide.md"
                                          :version_date "2026-04-02"}}
                   "src-dated-only" {:path "style.md"
                                     :container web-dated-container
                                     :span web-dated-span
                                     :hashes web-dated-hashes
                                     :witness {:witness_id "w-dated"
                                               :kind :web_doc
                                               :work_id "wk-style"
                                               :url "https://example.org/modular-design"
                                               :version_date "2026-03-15"}}
                   "src-priv" {:path "/private/internal-runbook.md"
                               :container priv-container
                               :span priv-span
                               :hashes priv-hashes
                               :witness {:witness_id "w-priv"
                                         :kind :local_file
                                         :path "/private/internal-runbook.md"
                                         :private true
                                         :copyrighted true}}}}

        ir-doc
        {:schema_version 1
         :id "engineering-guide"
         :title "Engineering Guide."
         :description "Guide with cited,\noriginal, and uncited rules."
         :tags ["reliability" "http"]
         :nodes [{:id "sec-http"
                  :kind :section
                  :title "HTTP | Retries"
                  :level 1
                  :children [{:id "principle-safe-get"
                              :kind :prose
                              :title "Safe GET Semantics:"
                              :verification_status :verified
                              :reasons [{:audience :maintainer :text "Grounded directly in RFC 9110.\nSecond wrapped line"}]
                              :citations [{:source_id "src-rfc" :mode :cite}
                                          {:source_id "src-guide"
                                           :mode :diverge
                                           :notes "Cap retry attempts at 3\nfor interactive calls."}]
                              :rejected_alternatives [{:option "Retry POST automatically"
                                                       :reasons [{:audience :maintainer :text "POST is not idempotent."}]
                                                       :witness_ids ["w-rfc"]}]
                              :body "GET requests are safe and may be retried."}
                             {:id "derived-retry-rule"
                              :kind :prose
                              :title "Bounded Retry Rule"
                              :verification_status :verified
                              :reasons [{:audience :maintainer :text "Derived from safe GET principle."}]
                              :traces_to [{:to "principle-safe-get"
                                           :relation :derives_from
                                           :warrant {:kind "editorial"
                                                     :summary "Safe GET methods allow bounded retries."
                                                     :verifier "manual-review"}}]
                              :body "Retry GET requests up to 3 times with jitter."}
                             {:id "claim-dated-range"
                              :kind :prose
                              :title "Keep Modules Small"
                              :verification_status :verified
                              :citations [{:source_id "src-dated-only" :mode :cite}]
                              :body "Keep modules focused on a single seam."}
                             {:id "sec-sub-ops"
                              :kind :section
                              :title "Operations"
                              :level 2
                              :children [{:id "claim-private-ops"
                                          :kind :prose
                                          :title "Runbook Threshold"
                                          :verification_status :verified
                                          :reasons [{:audience :maintainer
                                                     :text "Threshold copied from /private/internal-runbook.md."}]
                                          :citations [{:source_id "src-priv" :mode :cite}]
                                          :body "Keep threshold aligned with /private/internal-runbook.md."}]}]}
                 {:id "sec-style"
                  :kind :section
                  :title "Style & Legacy"
                  :level 1
                  :children [{:id "pref-explicit-maps"
                              :kind :prose
                              :title "Prefer Explicit Maps"
                              :origin :original
                              :verification_status :unsupported
                              :reasons [{:audience :maintainer :text "Intentional house style preference."}]
                              :body "Prefer keyword maps over positional tuples."}
                             {:id "legacy-uncited-rule"
                              :kind :prose
                              :title "Legacy Rule"
                              :verification_status :unverified
                              :body "Avoid deeply nested callbacks."}]}]}

        ledger-doc
        {:schema_version 1
         :ledger_id "obs-retries"
         :entries [{:id "obs-1"
                    :observed_at "2026-04-01"
                    :outcome :confirmed
                    :artifact_hashes {"rfc.html" (:file_sha256 rfc-hashes)}}]}

        enforcement-doc
        {"schema_version" "1.0"
         "targets"
         {"repo"
          {"in_loop" [{"rule_id" "http|bounded-retry"
                       "stage" "post-edit"
                       "tool" "clj-kondo"
                       "mode" "error"
                       "kind" "fail"
                       "wiring_status" "verified"
                       "fail_policy" "fail_closed"
                       "enforcement_strength" "deterministic"
                       "capability_gaps" []
                       "bypass_surfaces" []}]
           "local_vcs" []
           "nix_check" [{"rule_id" "pref-explicit-maps"
                         "stage" "pre-commit"
                         "tool" "ast-grep"
                         "mode" "warn"
                         "kind" "review"
                         "wiring_status" "unverified"
                         "fail_policy" "fail_open"
                         "enforcement_strength" "bypassable_deterministic"
                         "capability_gaps" []
                         "bypass_surfaces" []}]
           "forge_gate" []
           "periodic" []}}
         "rule_summary"
         {"http|bounded-retry"
          {"highest_strength" "deterministic"
           "enforced_buckets" ["in_loop"]
           "advisory_buckets" []
           "wiring_status" "verified"
           "fail_policy" "fail_closed"
           "has_non_bypassable_anchor" true
           "capability_gaps" []
           "bypass_surfaces" []
           "traces_to" ["derived-retry-rule"]}
          "pref-explicit-maps"
          {"highest_strength" "bypassable_deterministic"
           "enforced_buckets" []
           "advisory_buckets" ["nix_check"]
           "wiring_status" "unverified"
           "fail_policy" "fail_open"
           "has_non_bypassable_anchor" false
           "capability_gaps" []
           "bypass_surfaces" []}}
         "capability_gaps" []
         "bypass_surfaces" []}]
    {:project {:sources sources-catalog
               :ir ir-doc
               :ledgers [ledger-doc]}
     :fresh-store {"src-rfc" {"rfc.html" rfc-html}
                   "src-guide" {"guide.md" guide-md}
                   "src-dated-only" {"style.md" web-dated-md}
                   "src-priv" {"/private/internal-runbook.md" priv-md}}
     :drifted-store {"src-rfc" {"rfc.html" "<html><body><article><main><p>Section 9.2.1: GET is safe and cacheable. Clients may retry.</p></main></article></body></html>"}
                     "src-guide" {"guide.md" "# Retries\n\nAlways bound retry budgets strictly!\n\nUse jitter.\n"}
                     "src-dated-only" {"style.md" web-dated-md}
                     "src-priv" {"/private/internal-runbook.md" "# Runbook\n\nSecret threshold is 99.\n"}}
     :enforcement enforcement-doc}))

;; ---------------------------------------------------------------------------
;; Tests
;; ---------------------------------------------------------------------------

(deftest golden-ir-origin-buckets-links-details-and-lint-test
  (let [{:keys [project drifted-store enforcement]} (rich-project-fixture)
        vm-res (api/view-model project {:source-store drifted-store
                                        :enforcement enforcement
                                        :as-of "2026-04-05"})
        vm (:value vm-res)
        proj-ir (citations-md/build-projection vm)
        md-1 (citations-md/render vm)
        md-2 (citations-md/render vm)
        json-roundtrip (json/parse-string (hash/canonical-json vm))
        md-from-json (citations-md/render-result json-roundtrip)]
    (is (result/ok? vm-res) (pr-str vm-res))
    (is (result/ok? md-from-json) (pr-str md-from-json))

    (testing "is byte-for-byte deterministic across Clojure and JSON-decoded ViewModel inputs"
      (is (= md-1 md-2))
      (is (= md-1 (:value md-from-json))))

    (testing "passes sentence-per-line, structural Markdown lint, and GFM <details> syntax checks"
      (assert-valid-markdown! md-1))

    (testing "builds exact structured IR with origin-separated buckets and normalized headings"
      (is (= "Citations — Engineering Guide" (:title proj-ir)))
      (is (= [:cited :original :uncited] (mapv :origin (:sections proj-ir))))
      (is (= ["Cited engineering advice" "Personal preferences" "Uncited rules"]
             (mapv :heading (:sections proj-ir))))
      (is (= 4 (count (get-in proj-ir [:sections 0 :items]))))
      (is (= 1 (count (get-in proj-ir [:sections 1 :items]))))
      (is (= 1 (count (get-in proj-ir [:sections 2 :items])))))

    (testing "emits header, summary counts table, and all three origin sections in canonical order"
      (is (string/starts-with? md-1 "# Citations — Engineering Guide\n\n"))
      (is (string/includes? md-1 "| Origin | [Cited engineering advice](#cited-engineering-advice) (`cited`) | 4 |"))
      (is (string/includes? md-1 "| Origin | [Personal preferences](#personal-preferences) (`original`) | 1 |"))
      (is (string/includes? md-1 "| Origin | [Uncited rules](#uncited-rules) (`uncited`) | 1 |"))
      (is (string/includes? md-1 "| Drift | Fresh (`fresh`) | 1 |"))
      (is (string/includes? md-1 "| Drift | Quote drift (`quote_drift`) | 3 |"))
      (is (string/includes? md-1 "| Drift | Unanchored (`unanchored`) | 2 |"))
      (is (string/includes? md-1 "| Enforcement (`norma`) | Blocking (`blocking`) | 1 |"))
      (is (string/includes? md-1 "| Enforcement (`norma`) | Advisory (`advisory`) | 1 |"))
      (is (string/includes? md-1 "| Enforcement (`norma`) | Prompt-only (`prompt_only`) | 4 |"))
      (is (string/includes? md-1 "| Total | All items | 6 |"))
      (let [i-cited (.indexOf ^String md-1 "## Cited engineering advice")
            i-orig (.indexOf ^String md-1 "## Personal preferences")
            i-uncited (.indexOf ^String md-1 "## Uncited rules")]
        (is (< 0 i-cited i-orig i-uncited))))

    (testing "escapes literal pipes inside inline code cells and section titles, and uses em-dash for empty cells"
      (is (string/includes? md-1 "`http\\|bounded-retry`"))
      (is (string/includes? md-1 "HTTP \\| Retries"))
      ;; Standalone or missing fields render em-dash
      (let [standalone-vm {:schema_version 1
                           :summary {:total 1
                                     :origin {:cited 0 :original 0 :uncited 1}
                                     :drift {:fresh 0 :ambient_update 0 :context_drift 0 :quote_drift 0 :unanchored 1}
                                     :enforcement {:blocking 0 :advisory 0 :prompt_only 1}}
                           :sections []
                           :items [{:id "bare-rule"
                                    :disposition :included
                                    :origin :uncited
                                    :ground_witness_ids []
                                    :ground_source_ids []
                                    :ground_work_ids []
                                    :pin_cite_ids []
                                    :reasoning_breadcrumbs []
                                    :maintainer_reasons []
                                    :agent_reasons []
                                    :diverge_notes []
                                    :rejected_alternatives []
                                    :drift_badge {:status :unanchored :failed false}
                                    :enforcement_badge {:mode :prompt_only :rule_ids [] :stages [] :tools []}}]
                           :pin_cite_cards {}
                           :ledgers []}
            standalone-md (citations-md/render standalone-vm)]
        (assert-valid-markdown! standalone-md)
        (is (string/includes? standalone-md "| `uncited` | `unanchored` | `prompt_only` | — | — |"))))

    (testing "renders transitively flattened ground pin-cites with visible primary + version_url snapshot links and W3C quote context"
      (is (string/includes? md-1 "[HTTP Semantics](https://example.org/rfc9110) ([archived 2026-04-01](https://archive.example.org/rfc9110))"))
      (is (string/includes? md-1 "[Modular Design Notes](https://example.org/modular-design) (2026-03-15)"))
      (is (string/includes? md-1 "Reliability Guide (2026-04-02)"))
      (is (string/includes? md-1 "> …Section 9.2.1: **GET is safe.** Clients may retry.…"))
      (is (string/includes? md-1 "> Keep ... small."))
      (is (not (string/includes? md-1 "data-versionurl")))
      (is (not (string/includes? md-1 "data-originalurl"))))

    (testing "renders collapsible <details> blocks with breadcrumbs, relation/warrant, rationale, diverge notes, rejected alternatives, and unified drift diffs"
      (is (string/includes? md-1 "<summary><b>Derivation chain</b> (<code>1</code> step)</summary>\n\n"))
      (is (string/includes? md-1 "relation `derives_from`, warrant `editorial`, verifier `manual-review`: Safe GET methods allow bounded retries."))
      (is (string/includes? md-1 "<summary><b>Rationale and alternatives</b>"))
      (is (string/includes? md-1 "**Maintainer rationale:** Grounded directly in RFC 9110. Second wrapped line"))
      (is (string/includes? md-1 "**Divergence note:** Cap retry attempts at 3 for interactive calls."))
      (is (string/includes? md-1 "**Rejected alternative:** Retry POST automatically (`w-rfc`) — POST is not idempotent."))
      (is (string/includes? md-1 "<summary><b>Drift diff</b> (<code>quote_drift</code>, <code>2</code> citations)</summary>\n\n"))
      (is (string/includes? md-1 "```diff\n--- pinned/rfc.html"))
      (is (string/includes? md-1 "```diff\n--- pinned/guide.md")))

    (testing "renders observation ledgers summary table when ledgers are present"
      (is (string/includes? md-1 "## Observation ledgers"))
      (is (string/includes? md-1 "| `obs-retries` | 2026-04-05 | 1 | 1 | 0 | 0 | 0 |")))

    (testing "preserves view-model privacy redactions with zero leaked private paths, excerpts, or diffs"
      (is (not (string/includes? md-1 "/private/internal-runbook.md")))
      (is (not (string/includes? md-1 "Secret threshold is 42")))
      (is (not (string/includes? md-1 "Secret threshold is 99")))
      (is (string/includes? md-1 path-placeholder))
      (is (string/includes? md-1 excerpt-placeholder))
      (is (string/includes? md-1 "Unified diff redacted for private or copyrighted witness")))))

(deftest omits-empty-origin-sections-while-keeping-zero-counts-in-summary-test
  (let [vm {:schema_version 1
            :summary {:total 1
                      :origin {:cited 0 :original 1 :uncited 0}
                      :drift {:fresh 0 :ambient_update 0 :context_drift 0 :quote_drift 0 :unanchored 1}
                      :enforcement {:blocking 0 :advisory 0 :prompt_only 1}}
            :sections []
            :items [{:id "taste-1"
                     :title "House Taste"
                     :disposition :included
                     :origin :original
                     :summary "Prefer explicit maps."
                     :ground_witness_ids []
                     :ground_source_ids []
                     :ground_work_ids []
                     :pin_cite_ids []
                     :reasoning_breadcrumbs []
                     :maintainer_reasons []
                     :agent_reasons []
                     :diverge_notes []
                     :rejected_alternatives []
                     :drift_badge {:status :unanchored :failed false}
                     :enforcement_badge {:mode :prompt_only :rule_ids [] :stages [] :tools []}}]
            :pin_cite_cards {}
            :ledgers []}
        md (citations-md/render vm)]
    (assert-valid-markdown! md)
    (is (string/includes? md "| Origin | Cited engineering advice (`cited`) | 0 |"))
    (is (string/includes? md "| Origin | [Personal preferences](#personal-preferences) (`original`) | 1 |"))
    (is (string/includes? md "| Origin | Uncited rules (`uncited`) | 0 |"))
    (is (not (string/includes? md "## Cited engineering advice")))
    (is (string/includes? md "## Personal preferences"))
    (is (not (string/includes? md "## Uncited rules")))
    (is (not (string/includes? md "## Observation ledgers")))))

(deftest defensive-privacy-redaction-on-unredacted-private-web-and-local-cards-test
  (let [unredacted-vm
        {:schema_version 1
         :summary {:total 2
                   :origin {:cited 2 :original 0 :uncited 0}
                   :drift {:fresh 1 :ambient_update 0 :context_drift 0 :quote_drift 1 :unanchored 0}
                   :enforcement {:blocking 0 :advisory 0 :prompt_only 2}}
         :sections []
         :items [{:id "c-private-web"
                  :title "Internal Wiki Claim"
                  :disposition :included
                  :origin :cited
                  :summary "See https://wiki.private.example/secret-page for details."
                  :ground_witness_ids ["w-priv-web"]
                  :ground_source_ids ["src-priv-web"]
                  :ground_work_ids []
                  :pin_cite_ids ["src-priv-web"]
                  :reasoning_breadcrumbs []
                  :maintainer_reasons [{:audience :maintainer
                                        :text "Archived at https://archive.private.example/snap-1."}]
                  :agent_reasons []
                  :diverge_notes []
                  :rejected_alternatives [{:option "Old approach"
                                           :witness_ids ["w-priv-web"]
                                           :reasons [{:audience :maintainer :text "Superseded."}]}]
                  :drift_badge {:status :quote_drift
                                :failed true
                                :diff {:diff "--- pinned\n+++ observed\n-TOP SECRET OLD\n+TOP SECRET NEW\n"}
                                :citations [{:source_id "src-priv-web"
                                             :pin_cite_id "src-priv-web"
                                             :status :quote_drift
                                             :failed true
                                             :diff {:diff "--- pinned\n+++ observed\n-TOP SECRET OLD\n+TOP SECRET NEW\n"}}]}
                  :enforcement_badge {:mode :prompt_only :rule_ids [] :stages [] :tools []}}
                 {:id "c-public-archive-no-date"
                  :title "Public Undated Archive"
                  :disposition :included
                  :origin :cited
                  :ground_witness_ids ["w-pub"]
                  :ground_source_ids ["src-pub"]
                  :ground_work_ids []
                  :pin_cite_ids ["src-pub"]
                  :reasoning_breadcrumbs []
                  :maintainer_reasons []
                  :agent_reasons []
                  :diverge_notes []
                  :rejected_alternatives []
                  :drift_badge {:status :fresh :failed false}
                  :enforcement_badge {:mode :prompt_only :rule_ids [] :stages [] :tools []}}]
         :pin_cite_cards
         {"src-priv-web" {:pin_cite_id "src-priv-web"
                          :source_id "src-priv-web"
                          :witness_id "w-priv-web"
                          :kind :web_doc
                          :title "Secret Internal Wiki"
                          :url "https://wiki.private.example/secret-page"
                          :version_url "https://archive.private.example/snap-1"
                          :version_date "2026-04-01"
                          :excerpt "TOP SECRET COPYRIGHTED PASSAGE"
                          :span {:type "TextQuoteSelector"
                                 :exact "TOP SECRET COPYRIGHTED PASSAGE"
                                 :match_mode :raw_markdown}
                          :private true
                          :copyrighted true}
          "src-pub" {:pin_cite_id "src-pub"
                     :source_id "src-pub"
                     :witness_id "w-pub"
                     :kind :web_doc
                     :title "Public Spec (v1)"
                     :url "https://example.org/spec(v1)"
                     :version_url "https://archive.example.org/spec(v1)"}}
         :ledgers []}
        redacted-md (citations-md/render unredacted-vm)
        shown-md (citations-md/render unredacted-vm {:show-private true})]
    (assert-valid-markdown! redacted-md)
    (assert-valid-markdown! shown-md)

    (testing ":show-private false redacts private url, version_url, copyrighted excerpt, and diff"
      (is (not (string/includes? redacted-md "https://wiki.private.example/secret-page")))
      (is (not (string/includes? redacted-md "https://archive.private.example/snap-1")))
      (is (not (string/includes? redacted-md "TOP SECRET")))
      (is (string/includes? redacted-md "Secret Internal Wiki (2026-04-01, redacted)"))
      (is (string/includes? redacted-md (str "> " excerpt-placeholder)))
      (is (string/includes? redacted-md "`w-priv-web` (redacted)"))
      ;; Public undated archive link with parens in URL renders cleanly
      (is (string/includes? redacted-md "[Public Spec (v1)](<https://example.org/spec(v1)>) ([archived snapshot](<https://archive.example.org/spec(v1)>))")))

    (testing ":show-private true reveals private links, excerpts, and diffs explicitly"
      (is (string/includes? shown-md "[Secret Internal Wiki](https://wiki.private.example/secret-page) ([archived 2026-04-01](https://archive.private.example/snap-1))"))
      (is (string/includes? shown-md "TOP SECRET COPYRIGHTED PASSAGE"))
      (is (string/includes? shown-md "TOP SECRET NEW")))))

(deftest emit-and-api-build-citations-md-wiring-test
  (let [{:keys [project fresh-store enforcement]} (rich-project-fixture)]
    (testing "defaults.yaml configures emit.citations_filename to CITATIONS.md"
      (is (= "CITATIONS.md" (:citations_filename (defaults/section :emit)))))

    (testing "api/build omits CITATIONS.md by default and emits it when :emit-citations-md? true"
      (let [default-build (api/build project {:source-store fresh-store :as-of "2026-04-05"})
            with-cit (api/build project {:source-store fresh-store
                                         :enforcement enforcement
                                         :as-of "2026-04-05"
                                         :emit-citations-md? true})
            with-custom-path (api/build project {:source-store fresh-store
                                                 :as-of "2026-04-05"
                                                 :emit-citations-md? true
                                                 :citations-md-path "meta/guide/EVIDENCE.md"})
            with-config-filename (api/build (assoc project :defaults {:emit {:citations_filename "EVIDENCE.md"}})
                                            {:source-store fresh-store
                                             :as-of "2026-04-05"
                                             :emit-citations-md? true})]
        (is (result/ok? default-build) (pr-str default-build))
        (is (= ["output.md" "provenance.yaml" "rationale.md"]
               (vec (keys (get-in default-build [:value :files])))))
        (is (result/ok? with-cit) (pr-str with-cit))
        (is (= ["CITATIONS.md" "output.md" "provenance.yaml" "rationale.md"]
               (vec (keys (get-in with-cit [:value :files])))))
        (is (some? (get-in with-cit [:value :view-model])))
        (let [cit-md (get-in with-cit [:value :files "CITATIONS.md"])]
          (assert-valid-markdown! cit-md)
          (is (string/includes? cit-md "## Cited engineering advice"))
          (is (string/includes? cit-md "## Personal preferences"))
          (is (string/includes? cit-md "## Uncited rules"))
          (is (not (string/includes? cit-md "/private/internal-runbook.md"))))
        (is (result/ok? with-custom-path) (pr-str with-custom-path))
        (is (contains? (get-in with-custom-path [:value :files]) "meta/guide/EVIDENCE.md"))
        (is (result/ok? with-config-filename) (pr-str with-config-filename))
        (is (contains? (get-in with-config-filename [:value :files]) "EVIDENCE.md"))))

    (testing "citena.emit/emit fails closed when :emit-citations-md? true without :view-model"
      (let [res (emit/emit {:tree [] :records []} {:emit-primary? false
                                                   :emit-rationale? false
                                                   :emit-provenance? false
                                                   :emit-citations-md? true})]
        (is (result/err? res))
        (is (= :emit/missing-view-model (-> res :errors first :code)))))

    (testing "citena.emit.citations-md/render-result fails closed on invalid view-model"
      (let [res (citations-md/render-result {:schema_version 1})]
        (is (result/err? res))
        (is (= :schema/invalid (-> res :errors first :code)))))))
