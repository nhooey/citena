(ns citena.view-model-test
  "Unit tests for pure `:citena/ViewModel` derivation (`citena.view-model`,
  `citena.api/view-model`), Draft 2020-12 `view-model.schema.json` compliance,
  `norma` v`1.0` `effective-enforcement.yaml` joins, `citena.privacy`
  redaction, and `$XDG_CACHE_HOME/citena/views/` content-hash caching
  (`citena.shell.view-cache`)."
  (:require
   [babashka.fs :as bfs]
   [citena.api :as api]
   [citena.defaults :as defaults]
   [citena.hash :as hash]
   [citena.kernel.anchor :as kernel-anchor]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.shell.view-cache :as view-cache]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]])
  (:import
   (com.networknt.schema InputFormat SchemaRegistry SpecificationVersion)
   (java.nio.file Files Path)
   (java.nio.file.attribute PosixFilePermissions)))

(def ^:private path-placeholder
  (:redacted_path_placeholder (defaults/section :privacy)))

(def ^:private excerpt-placeholder
  (:redacted_excerpt_placeholder (defaults/section :privacy)))

(defn- validate-draft-2020-12
  [schema-json instance-json]
  (let [registry (SchemaRegistry/withDefaultDialect SpecificationVersion/DRAFT_2020_12)
        compiled (.getSchema registry ^String schema-json InputFormat/JSON)]
    (.validate compiled ^String instance-json InputFormat/JSON)))

(defn- pin-fixture-hashes
  [raw-doc container span]
  (let [res (kernel-anchor/resolve-anchor raw-doc {:container container :span span})]
    (when (result/err? res)
      (throw (ex-info "Failed to pin fixture hashes" {:errors (:errors res)})))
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
                             :year 2025}}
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
         :title "Engineering Guide"
         :description "Guide with cited, original, and uncited rules."
         :tags ["reliability" "http"]
         :nodes [{:id "sec-http"
                  :kind :section
                  :title "HTTP Retries"
                  :level 1
                  :children [{:id "principle-safe-get"
                              :kind :prose
                              :title "Safe GET Semantics"
                              :verification_status :verified
                              :reasons [{:audience :maintainer :text "Grounded directly in RFC 9110."}
                                        {:audience :agent :text "Treat GET as safe."}]
                              :citations [{:source_id "src-rfc"
                                           :mode :cite}
                                          {:source_id "src-guide"
                                           :mode :diverge
                                           :notes "Cap retry attempts at 3 for interactive calls."}]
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
                                                     :summary "Safe GET methods allow bounded retries."}}]
                              :body "Retry GET requests up to 3 times with jitter."}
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
          {"in_loop" [{"rule_id" "http/bounded-retry"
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
           "nix_check" [{"rule_id" "http/bounded-retry"
                         "stage" "nix-check"
                         "tool" "clj-kondo"
                         "mode" "error"
                         "kind" "fail"
                         "wiring_status" "verified"
                         "fail_policy" "fail_closed"
                         "enforcement_strength" "deterministic"
                         "capability_gaps" []
                         "bypass_surfaces" []}
                        {"rule_id" "pref-explicit-maps"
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
         {"http/bounded-retry"
          {"highest_strength" "deterministic"
           "enforced_buckets" ["in_loop" "nix_check"]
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
                   "src-priv" {"/private/internal-runbook.md" priv-md}}
     :drifted-store {"src-rfc" {"rfc.html" "<html><body><article><main><p>Section 9.2.1: GET is safe and cacheable. Clients may retry.</p></main></article></body></html>"}
                     "src-guide" {"guide.md" "# Retries\n\nAlways bound retry budgets strictly!\n\nUse jitter.\n"}
                     "src-priv" {"/private/internal-runbook.md" "# Runbook\n\nSecret threshold is 99.\n"}}
     :enforcement enforcement-doc}))

(deftest view-model-derivation-origins-drift-enforcement-and-schema-test
  (let [{:keys [project drifted-store enforcement]} (rich-project-fixture)
        vm-res (api/view-model project {:source-store drifted-store
                                        :enforcement enforcement
                                        :as-of "2026-04-05"})
        vm-res-2 (api/view-model project {:source-store drifted-store
                                          :enforcement enforcement
                                          :as-of "2026-04-05"})
        exported-schemas (schema/export-json-schemas)
        vm-schema-json (get exported-schemas "view-model.schema.json")]
    (is (result/ok? vm-res) (pr-str vm-res))
    (is (some? vm-schema-json))

    (let [vm (:value vm-res)
          items-by-id (into {} (map (juxt :id identity)) (:items vm))
          canonical-1 (hash/canonical-json vm)
          canonical-2 (hash/canonical-json (:value vm-res-2))]
      (testing "is strictly deterministic across repeated pure runs"
        (is (= vm (:value vm-res-2)))
        (is (= canonical-1 canonical-2)))

      (testing "validates against exported Draft 2020-12 view-model.schema.json"
        (is (empty? (validate-draft-2020-12 vm-schema-json canonical-1))))

      (testing "computes accurate summary counts across origin, drift, and enforcement"
        (is (= {:total 5
                :origin {:cited 3 :original 1 :uncited 1}
                :drift {:fresh 0 :ambient_update 0 :context_drift 0 :quote_drift 3 :unanchored 2}
                :enforcement {:blocking 1 :advisory 1 :prompt_only 3}}
               (:summary vm))))

      (testing "preserves hierarchical sections in composed document order with rolled-up summaries"
        (is (= ["sec-http" "sec-style"] (mapv :id (:sections vm))))
        (let [[sec-http sec-style] (:sections vm)]
          (is (= ["principle-safe-get" "derived-retry-rule"] (:item_ids sec-http)))
          (is (= 3 (get-in sec-http [:summary :total])))
          (is (= 3 (get-in sec-http [:summary :origin :cited])))
          (is (= 1 (get-in sec-http [:summary :enforcement :blocking])))
          (is (= ["sec-sub-ops"] (mapv :id (:children sec-http))))
          (is (= ["claim-private-ops"] (get-in sec-http [:children 0 :item_ids])))
          (is (= ["pref-explicit-maps" "legacy-uncited-rule"] (:item_ids sec-style)))
          (is (= {:cited 0 :original 1 :uncited 1} (get-in sec-style [:summary :origin])))))

      (testing "flattens transitive ground witnesses, pin_cite_ids, and enriched breadcrumbs for multi-hop claims"
        (let [derived (get items-by-id "derived-retry-rule")
              principle (get items-by-id "principle-safe-get")]
          (is (= :cited (:origin derived)))
          (is (= ["w-guide" "w-rfc"] (:ground_witness_ids derived)))
          (is (= ["src-guide" "src-rfc"] (:ground_source_ids derived)))
          (is (= ["wk-guide" "wk-rfc"] (:ground_work_ids derived)))
          (is (= ["src-rfc" "src-guide"] (:pin_cite_ids derived)))
          (is (= ["src-rfc" "src-guide"] (:pin_cite_ids principle)))
          (is (= 1 (count (:reasoning_breadcrumbs derived))))
          (let [bc (first (:reasoning_breadcrumbs derived))]
            (is (= "derived-retry-rule" (:from bc)))
            (is (= "principle-safe-get" (:to bc)))
            (is (= :derives_from (:relation bc)))
            (is (= "editorial" (get-in bc [:warrant :kind])))
            (is (= ["Cap retry attempts at 3 for interactive calls."] (:diverge_notes bc)))
            (is (= 1 (count (:rejected_alternatives bc)))))
          (is (= ["Cap retry attempts at 3 for interactive calls."] (:diverge_notes principle)))
          (is (= 1 (count (:rejected_alternatives principle))))))

      (testing "produces deduplicated pin_cite_cards with canonical W3C selectors and Robust Links"
        (let [rfc-card (get-in vm [:pin_cite_cards "src-rfc"])]
          (is (= "src-rfc" (:pin_cite_id rfc-card)))
          (is (= "CssSelector" (get-in rfc-card [:container :type])))
          (is (= "article main" (get-in rfc-card [:container :value])))
          (is (= "TextQuoteSelector" (get-in rfc-card [:span :type])))
          (is (= "GET is safe." (get-in rfc-card [:span :exact])))
          (is (= "Section 9.2.1: " (get-in rfc-card [:span :prefix])))
          (is (= " Clients may retry." (get-in rfc-card [:span :suffix])))
          (is (= "GET is safe." (:excerpt rfc-card)))
          (is (= "https://example.org/rfc9110" (:url rfc-card)))
          (is (= "https://archive.example.org/rfc9110" (:version_url rfc-card)))
          (is (= "2026-04-01" (:version_date rfc-card)))
          (is (some? (get-in rfc-card [:hashes :quote_sha256])))))

      (testing "attaches unified diffs for quote_drift and context_drift"
        (let [principle (get items-by-id "principle-safe-get")
              derived (get items-by-id "derived-retry-rule")
              guide-cit-drift (some #(when (= "src-guide" (:source_id %)) %)
                                    (get-in principle [:drift_badge :citations]))]
          (is (= :quote_drift (get-in principle [:drift_badge :status])))
          (is (true? (get-in principle [:drift_badge :failed])))
          (is (string/includes? (get-in principle [:drift_badge :diff :diff] "") "--- pinned/rfc.html"))
          (is (= :context_drift (:status guide-cit-drift)))
          (is (string/includes? (get-in guide-cit-drift [:diff :diff] "") "--- pinned/guide.md"))
          ;; Multi-hop derived claim inherits worst drift badge from its ground sources
          (is (= :quote_drift (get-in derived [:drift_badge :status])))))

      (testing "joins norma v1.0 effective-enforcement badges accurately"
        (let [derived (get items-by-id "derived-retry-rule")
              pref (get items-by-id "pref-explicit-maps")
              uncited (get items-by-id "legacy-uncited-rule")]
          (is (= {:mode :blocking
                  :highest_strength :deterministic
                  :wiring_status :verified
                  :fail_policy :fail_closed
                  :rule_ids ["http/bounded-retry"]
                  :stages ["nix-check" "post-edit"]
                  :tools ["clj-kondo"]
                  :buckets ["in_loop" "nix_check"]}
                 (:enforcement_badge derived)))
          (is (= {:mode :advisory
                  :highest_strength :bypassable_deterministic
                  :wiring_status :unverified
                  :fail_policy :fail_open
                  :rule_ids ["pref-explicit-maps"]
                  :stages ["pre-commit"]
                  :tools ["ast-grep"]
                  :buckets ["nix_check"]}
                 (:enforcement_badge pref)))
          (is (= {:mode :prompt_only
                  :rule_ids []
                  :stages []
                  :tools []}
                 (:enforcement_badge uncited)))))

      (testing "redacts private witnesses, diffs, excerpts, and paths by default and reveals with :show-private true"
        (let [priv-card (get-in vm [:pin_cite_cards "src-priv"])
              priv-item (get items-by-id "claim-private-ops")
              vm-priv-res (api/view-model project {:source-store drifted-store
                                                   :enforcement enforcement
                                                   :show-private true
                                                   :as-of "2026-04-05"})
              vm-priv (:value vm-priv-res)
              priv-card-shown (get-in vm-priv [:pin_cite_cards "src-priv"])]
          (is (true? (:redacted priv-card)))
          (is (= path-placeholder (:path priv-card)))
          (is (= excerpt-placeholder (:excerpt priv-card)))
          (is (= excerpt-placeholder (get-in priv-card [:span :exact])))
          (is (= excerpt-placeholder (get-in priv-item [:drift_badge :diff :diff])))
          (is (not (string/includes? canonical-1 "/private/internal-runbook.md")))
          (is (not (string/includes? canonical-1 "Secret threshold is 42")))
          (is (not (string/includes? canonical-1 "Secret threshold is 99")))
          ;; With :show-private true
          (is (result/ok? vm-priv-res))
          (is (empty? (validate-draft-2020-12 vm-schema-json (hash/canonical-json vm-priv))))
          (is (= "/private/internal-runbook.md" (:path priv-card-shown)))
          (is (= "Secret threshold is 42." (:excerpt priv-card-shown))))))))

(deftest view-model-pin-cite-deduplication-and-distinct-overlays-test
  (let [doc "# Guide\n\nAlpha rule.\n\nBeta rule.\n"
        container {:kind :heading_section :heading_path ["guide"]}
        span-a {:exact "Alpha rule." :match_mode :raw_markdown}
        span-b {:exact "Beta rule." :match_mode :raw_markdown}
        hashes-a (pin-fixture-hashes doc container span-a)
        hashes-b (pin-fixture-hashes doc container span-b)
        proj {:sources {:schema_version 1
                        :sources {"src-g" {:path "guide.md"
                                           :container container
                                           :span span-a
                                           :hashes hashes-a
                                           :witness {:witness_id "w-g"
                                                     :kind :web_doc
                                                     :url "https://example.org/guide"}}}}
              :ir {:schema_version 1
                   :id "dedup-doc"
                   :nodes [{:id "c1"
                            :kind :prose
                            :verification_status :verified
                            :citations [{:source_id "src-g" :mode :cite}]
                            :body "Claim 1."}
                           {:id "c2"
                            :kind :prose
                            :verification_status :verified
                            :citations [{:source_id "src-g" :mode :cite}]
                            :body "Claim 2."}
                           {:id "c3"
                            :kind :prose
                            :verification_status :verified
                            :citations [{:source_id "src-g"
                                         :mode :cite
                                         :span span-b
                                         :hashes hashes-b}]
                            :body "Claim 3."}]}}
        vm-res (api/view-model proj {:source-store {"src-g" {"guide.md" doc}}})]
    (is (result/ok? vm-res) (pr-str vm-res))
    (let [vm (:value vm-res)
          by-id (into {} (map (juxt :id identity)) (:items vm))
          c1-pids (:pin_cite_ids (get by-id "c1"))
          c2-pids (:pin_cite_ids (get by-id "c2"))
          c3-pids (:pin_cite_ids (get by-id "c3"))]
      (is (= ["src-g"] c1-pids))
      (is (= c1-pids c2-pids))
      (is (= 1 (count c3-pids)))
      (is (not= (first c1-pids) (first c3-pids)))
      (is (string/starts-with? (first c3-pids) "src-g#"))
      (is (= 2 (count (:pin_cite_cards vm))))
      (is (= "Beta rule." (get-in vm [:pin_cite_cards (first c3-pids) :excerpt]))))))

(deftest view-model-standalone-citations-manifest-test
  (let [proj {:sources {:schema_version 1
                        :sources {"src-1" {:witness {:witness_id "w-1"
                                                     :kind :web_doc
                                                     :url "https://example.org/spec"
                                                     :version_date "2026-04-01"}}}}
              :citations {:schema_version 1
                          :verification_status :verified
                          :citations [{:source_id "src-1" :mode :cite}]}}
        vm-res (api/view-model proj {:skip-drift? true})]
    (is (result/ok? vm-res) (pr-str vm-res))
    (is (= [] (:sections (:value vm-res))))
    (is (= 1 (count (:items (:value vm-res)))))
    (is (= "manifest" (get-in vm-res [:value :items 0 :id])))
    (is (= :cited (get-in vm-res [:value :items 0 :origin])))))

(deftest view-model-invariant-rejects-dangling-pin-cite-id-test
  (let [bad-vm {:schema_version 1
                :summary {:total 1
                          :origin {:cited 1 :original 0 :uncited 0}
                          :drift {:fresh 0 :ambient_update 0 :context_drift 0 :quote_drift 0 :unanchored 1}
                          :enforcement {:blocking 0 :advisory 0 :prompt_only 1}}
                :sections []
                :items [{:id "c1"
                         :disposition :included
                         :origin :cited
                         :ground_witness_ids []
                         :ground_source_ids []
                         :ground_work_ids []
                         :pin_cite_ids ["missing-card"]
                         :reasoning_breadcrumbs []
                         :maintainer_reasons []
                         :agent_reasons []
                         :diverge_notes []
                         :rejected_alternatives []
                         :drift_badge {:status :unanchored :failed false}
                         :enforcement_badge {:mode :prompt_only :rule_ids [] :stages [] :tools []}}]
                :pin_cite_cards {}
                :ledgers []}
        res (schema/validate :citena/ViewModel bad-vm)]
    (is (result/err? res))
    (is (= :schema/dangling-pin-cite-id (-> res :errors first :code)))))

(deftest view-cache-hit-miss-permissions-invalidation-and-no-cache-test
  (let [{:keys [project fresh-store enforcement]} (rich-project-fixture)
        tmp-root (bfs/create-temp-dir {:prefix "citena-view-cache-test-"})]
    (try
      (let [xdg-dir (str (bfs/path tmp-root "xdg-cache"))
            base-opts {:xdg-cache-home xdg-dir
                       :source-store fresh-store
                       :enforcement enforcement
                       :as-of "2026-04-05"}
            r1 (view-cache/resolve-view-model! project base-opts)
            r2 (view-cache/resolve-view-model! project base-opts)]
        (testing "first run misses and writes canonical JSON with 0o700 dir and 0o600 file; second run hits"
          (is (result/ok? r1) (pr-str r1))
          (is (result/ok? r2) (pr-str r2))
          (is (= :miss (:cache-status (:value r1))))
          (is (= :hit (:cache-status (:value r2))))
          (is (= (:cache-key (:value r1)) (:cache-key (:value r2))))
          (is (= (:cache-path (:value r1)) (:cache-path (:value r2))))
          (is (= (:json (:value r1)) (:json (:value r2))))
          (is (= (:view-model (:value r1)) (:view-model (:value r2))))
          (let [^Path views-dir (bfs/path xdg-dir "citena" "views")
                ^Path cached-file (bfs/path (:cache-path (:value r1)))]
            (is (= (str (bfs/path views-dir (str (:cache-key (:value r1)) ".json")))
                   (str cached-file)))
            (is (bfs/regular-file? cached-file))
            (is (= "rwx------" (PosixFilePermissions/toString (Files/getPosixFilePermissions views-dir (into-array java.nio.file.LinkOption [])))))
            (is (= "rw-------" (PosixFilePermissions/toString (Files/getPosixFilePermissions cached-file (into-array java.nio.file.LinkOption [])))))
            ;; Canonical RFC 8785 JSON on disk equals in-memory canonical JSON
            (is (= (:json (:value r1)) (slurp (.toFile cached-file) :encoding "UTF-8")))))

        (testing "mutating source snapshot, document node, effective-enforcement, show-private, or version invalidates cache key"
          (let [k-base (:cache-key (:value r1))
                mutated-store (assoc-in fresh-store ["src-guide" "guide.md"]
                                        "# Retries\n\nMutated snapshot body.\n\nUse jitter.\n")
                mutated-doc (assoc-in project [:ir :nodes 1 :children 1 :body]
                                      "Mutated document node body.")
                mutated-enf (assoc-in enforcement ["rule_summary" "http/bounded-retry" "fail_policy"]
                                      "fail_open")
                r-store (view-cache/resolve-view-model! project (assoc base-opts :source-store mutated-store))
                r-doc (view-cache/resolve-view-model! mutated-doc base-opts)
                r-enf (view-cache/resolve-view-model! project (assoc base-opts :enforcement mutated-enf))
                r-priv (view-cache/resolve-view-model! project (assoc base-opts :show-private true))
                r-ver (view-cache/resolve-view-model! project (assoc base-opts :citena-version "9.9.9"))
                all-keys [k-base
                          (:cache-key (:value r-store))
                          (:cache-key (:value r-doc))
                          (:cache-key (:value r-enf))
                          (:cache-key (:value r-priv))
                          (:cache-key (:value r-ver))]]
            (is (every? result/ok? [r-store r-doc r-enf r-priv r-ver]))
            (is (= (count all-keys) (count (set all-keys)))
                (str "Expected 6 distinct cache keys, got: " (pr-str all-keys)))
            (is (every? #(= :miss (:cache-status (:value %)))
                        [r-store r-doc r-enf r-priv r-ver]))))

        (testing "corrupt cached file is ignored and atomically replaced on next run"
          (spit (:cache-path (:value r1)) "{not valid json")
          (let [r-rebuilt (view-cache/resolve-view-model! project base-opts)
                r-rehit (view-cache/resolve-view-model! project base-opts)]
            (is (result/ok? r-rebuilt))
            (is (= :miss (:cache-status (:value r-rebuilt))))
            (is (= :hit (:cache-status (:value r-rehit))))
            (is (= (:json (:value r1)) (:json (:value r-rehit))))))

        (testing "--no-cache performs zero writes under $XDG_CACHE_HOME"
          (let [no-cache-xdg (str (bfs/path tmp-root "no-cache-xdg"))
                r-nc (view-cache/resolve-view-model! project (assoc base-opts
                                                                    :xdg-cache-home no-cache-xdg
                                                                    :no-cache true))]
            (is (result/ok? r-nc) (pr-str r-nc))
            (is (= :bypassed (:cache-status (:value r-nc))))
            (is (nil? (:cache-path (:value r-nc))))
            (is (= (:json (:value r1)) (:json (:value r-nc))))
            (is (not (bfs/exists? no-cache-xdg)))))

        (testing "unwritable cache directory skips cache writes cleanly without failing"
          (let [blocker (bfs/path tmp-root "not-a-dir")
                _ (spit (.toFile blocker) "regular file blocking dir creation")
                r-unwritable (view-cache/resolve-view-model! project (assoc base-opts
                                                                            :cache-dir (str blocker)))]
            (is (result/ok? r-unwritable) (pr-str r-unwritable))
            (is (= :skipped (:cache-status (:value r-unwritable))))
            (is (nil? (:cache-path (:value r-unwritable))))
            (is (= (:json (:value r1)) (:json (:value r-unwritable)))))))
      (finally
        (bfs/delete-tree tmp-root)))))
