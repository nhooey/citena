(ns citena.api-test
  (:require
   [citena.anchor :as anchor]
   [citena.api :as api]
   [citena.emit.markdown :as emit-md]
   [citena.hash :as hash]
   [citena.privacy :as privacy]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.synth :as synth]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]))

(def ^:private doc-bytes
  "# Guide\n\nAlways verify claims against primary sources before publishing.\n")

(def ^:private private-doc-bytes
  "# Internal\n\nSecret internal guidance that must stay redacted.\n")

(defn- anchor-for
  [source-id path text container span]
  (let [res (anchor/resolve-anchor text {:container container :span span})]
    (is (result/ok? res))
    {:source_id source-id
     :path path
     :container container
     :span span
     :hashes (:hashes (:value res))}))

(defn- mock-client-project
  []
  (let [pub-anchor (anchor-for "pub-guide"
                               "guide.md"
                               doc-bytes
                               {:kind :heading_section :heading_path ["guide"]}
                               {:exact "Always verify claims against primary sources"
                                :match_mode :raw_markdown})
        priv-anchor (anchor-for "priv-note"
                                "/tmp/secret-notes.md"
                                private-doc-bytes
                                {:kind :heading_section :heading_path ["internal"]}
                                {:exact "Secret internal guidance"
                                 :match_mode :raw_markdown})]
    {:sources {:schema_version 1
               :works {"wk-guide" {:work_id "wk-guide"
                                   :title "Verification Guide"
                                   :authors ["A. Author"]}}
               :sources {"pub-guide" {:witness {:witness_id "w-pub"
                                                :kind :vcs_file
                                                :work_id "wk-guide"
                                                :repo "https://example.org/org/guide.git"
                                                :rev "abcdef0123456789"
                                                :path "guide.md"}
                                      :container (:container pub-anchor)
                                      :span (:span pub-anchor)
                                      :hashes (:hashes pub-anchor)}
                         "priv-note" {:witness {:witness_id "w-priv"
                                                :kind :local_file
                                                :path "/tmp/secret-notes.md"}
                                      :container (:container priv-anchor)
                                      :span (:span priv-anchor)
                                      :hashes (:hashes priv-anchor)}}}
     :ledgers [{:schema_version 1
                :ledger_id "skill-checks"
                :entries [{:id "obs-1"
                           :subject "check-rule"
                           :observed_at "2026-01-01"
                           :outcome :confirmed
                           :max_age_days 30
                           :artifact_hashes {"guide.md" (hash/sha256-string doc-bytes)}
                           :details {:runs 5 :passed true}}]}]
     :document {:schema_version 1
                :id "mock-skill"
                :title "Mock Skill"
                :nodes [{:id "sec-main"
                         :kind :section
                         :title "Core Rules"
                         :children [{:id "rule-core"
                                     :kind :prose
                                     :origin :derived
                                     :verification_status :verified
                                     :citations [{:id "g1"
                                                  :source_id "pub-guide"
                                                  :mode :transclude}]
                                     :reasons [{:audience :maintainer
                                                :text "Pinned to guide.md for auditability."}
                                               {:audience :agent
                                                :text "Verify claims before publishing."}]
                                     :body "Rule: {{ref:g1}}."}
                                    {:id "rule-priv"
                                     :kind :prose
                                     :origin :derived
                                     :verification_status :verified
                                     :citations [{:source_id "priv-note"
                                                  :mode :diverge
                                                  :notes "Adapted from /tmp/secret-notes.md."}]
                                     :body "Keep internal constraints private."}
                                    {:id "lint-kept"
                                     :kind :linter_rule
                                     :rule_name "require-sources"
                                     :omit false
                                     :agent_reason "Cite authoritative sources."
                                     :origin :original
                                     :verification_status :unsupported}
                                    {:id "lint-dropped"
                                     :kind :linter_rule
                                     :rule_name "skip-me"
                                     :omit true
                                     :origin :original
                                     :verification_status :unsupported}
                                    {:id "rule-heavy"
                                     :kind :prose
                                     :origin :original
                                     :verification_status :unsupported
                                     :tags ["tier-high"]
                                     :body "Extra guidance for high-tier models only."}]}
                        {:id "sec-collapse"
                         :kind :section
                         :title "Collapsed Section"
                         :children [{:id "lint-only-omitted"
                                     :kind :linter_rule
                                     :rule_name "invisible"
                                     :omit true
                                     :origin :original
                                     :verification_status :unsupported}]}]}}))

(def ^:private mock-leaf-handlers
  {:linter_rule
   {:schema [:map {:closed true}
             [:rule_name [:string {:min 1}]]
             [:omit :boolean]
             [:agent_reason {:optional true} [:string {:min 1}]]]
    :render-markdown (fn [node _ctx]
                       (when-not (:omit node)
                         (str "- **`" (:rule_name node) "`**: "
                              (or (:agent_reason node) "Enabled."))))}})

(def ^:private mock-detail-schemas
  {"skill-checks" [:map {:closed true}
                   [:runs [:int {:min 1}]]
                   [:passed :boolean]]})

(defn- mock-classifier
  [node {:keys [tier]}]
  (when (and (= "low" tier)
             (some #{"tier-high"} (:tags node)))
    {:disposition :omitted
     :reason {:audience :maintainer
              :text "Pruned for low-tier profile."}}))

(deftest api-in-memory-mock-client-lifecycle-test
  (let [proj (mock-client-project)
        store-fn (fn [{:keys [source-id path]}]
                   (case [source-id path]
                     ["pub-guide" "guide.md"] doc-bytes
                     ["priv-note" "/tmp/secret-notes.md"] private-doc-bytes
                     nil))
        base-opts {:source-store store-fn
                   :leaf-handlers mock-leaf-handlers
                   :ledger-detail-schemas mock-detail-schemas
                   :node-classifier mock-classifier
                   :ctx {:tier "low"}
                   :as-of "2026-01-15"}]
    (testing "load-project validates inputs against schemas and custom extensions"
      (let [loaded (api/load-project proj base-opts)]
        (is (result/ok? loaded))
        (is (some? (get-in loaded [:value :ir])))))

    (testing "rejects invalid ledger detail payload against :ledger-detail-schemas"
      (let [bad (assoc-in proj [:ledgers 0 :entries 0 :details :runs] 0)
            res (api/load-project bad base-opts)]
        (is (result/err? res))))

    (testing "verify passes fresh within max_age_days and fails once :as-of expires"
      (let [fresh-res (api/verify proj base-opts)
            expired-res (api/verify proj (assoc base-opts :as-of "2026-03-01"))]
        (is (result/ok? fresh-res))
        (is (true? (get-in fresh-res [:value :passed])))
        (is (result/ok? (schema/validate :citena/VerifyReport (:value fresh-res))))
        (is (= 0 (get-in fresh-res [:value :exit_code])))
        (is (result/ok? expired-res))
        (is (false? (get-in expired-res [:value :passed])))
        (is (result/ok? (schema/validate :citena/VerifyReport (:value expired-res))))
        (is (= 1 (get-in expired-res [:value :exit_code])))
        (is (some #{:ledger_expired} (get-in expired-res [:value :failures])))))

    (testing "build renders :leaf-handlers, collapses empty parent, applies :node-classifier and :primary-output"
      (let [build-res (api/build proj
                                 (assoc base-opts
                                        :primary-output {:path "SKILL.md"
                                                         :transform (fn [md _ctx]
                                                                      (str "---\nname: mock-skill\n---\n\n" md))}
                                        :projectors [(fn [_ctx]
                                                       {"extra/info.txt" "ok\n"})]))]
        (is (result/ok? build-res))
        (let [files (get-in build-res [:value :files])
              skill-md (get files "SKILL.md")
              rationale-md (get files "rationale.md")
              prov-yaml (get files "provenance.yaml")]
          (is (= ["SKILL.md" "extra/info.txt" "provenance.yaml" "rationale.md"]
                 (vec (keys files))))
          (is (string/starts-with? skill-md "---\nname: mock-skill\n---\n\n"))
          (is (string/includes? skill-md "Rule: Always verify claims against primary sources."))
          (is (string/includes? skill-md "`require-sources`"))
          (is (not (string/includes? skill-md "skip-me")))
          (is (not (string/includes? skill-md "Collapsed Section")))
          (is (not (string/includes? skill-md "high-tier models only")))
          (is (not (string/includes? skill-md "Pinned to guide.md")))
          (is (string/includes? rationale-md "Pruned for low-tier profile."))
          (is (not (string/includes? rationale-md "/tmp/secret-notes.md")))
          (is (string/includes? rationale-md "[redacted-local-file]"))
          (is (not (string/includes? prov-yaml "/tmp/secret-notes.md"))))))

    (testing "supports multi-profile :emit-primary? false with citena.emit.markdown/render"
      (let [low-res (api/build proj (assoc base-opts :emit-primary? false))
            high-res (api/compose proj (assoc base-opts :ctx {:tier "high"}))]
        (is (result/ok? low-res))
        (is (result/ok? high-res))
        (is (not (contains? (get-in low-res [:value :files]) "output.md")))
        (let [low-md (emit-md/render (get-in low-res [:value :context]))
              high-md (emit-md/render (:value high-res))]
          (is (not (string/includes? low-md "high-tier models only")))
          (is (string/includes? high-md "high-tier models only")))))

    (testing "drift, recover, provenance, pairs, and export-schemas run cleanly in memory"
      (let [drifted-store {"pub-guide" {"guide.md" (string/replace doc-bytes "verify claims" "verify ALL claims")}
                           "priv-note" {"/tmp/secret-notes.md" private-doc-bytes}}
            drift-res (api/drift proj (assoc base-opts :source-store drifted-store))
            recover-res (api/recover proj (assoc base-opts :source-store drifted-store))
            clusters-res (api/provenance proj (assoc base-opts :query :clusters))
            frontier-res (api/provenance proj (assoc base-opts :query :frontier))
            blast-res (api/provenance proj (assoc base-opts :query :blast-radius :target "wk-guide"))
            pairs-res (api/pairs proj base-opts)
            pairs-raw-res (api/pairs proj (assoc base-opts :show-private true))
            schemas-res (api/export-schemas)]
        (is (result/ok? drift-res))
        (is (= 1 (get-in drift-res [:value :summary :quote_drift])))
        (is (result/ok? recover-res))
        (is (false? (get-in recover-res [:value :mutated])))
        (is (= 1 (count (get-in recover-res [:value :proposals]))))
        (is (result/ok? clusters-res))
        (is (= 1 (count (get-in clusters-res [:value :works]))))
        (is (result/ok? frontier-res))
        (is (seq (get-in frontier-res [:value :derived])))
        (is (result/ok? blast-res))
        (is (some #{"rule-core"} (get-in blast-res [:value :nodes])))
        (is (result/ok? pairs-res))
        (is (not (string/includes? (pr-str (:value pairs-res)) "/tmp/secret-notes.md")))
        (is (result/ok? pairs-raw-res))
        (is (string/includes? (pr-str (:value pairs-raw-res)) "/tmp/secret-notes.md"))
        (is (result/ok? schemas-res))
        (is (= 14 (count (:value schemas-res))))
        (is (contains? (:value schemas-res) "config.schema.json"))
        (is (contains? (:value schemas-res) "defs.schema.json"))
        (is (contains? (:value schemas-res) "policy.schema.json"))
        (is (contains? (:value schemas-res) "routes.schema.json"))
        (is (contains? (:value schemas-res) "snapshot-check.schema.json"))
        (is (contains? (:value schemas-res) "verify-report.schema.json"))))))

(deftest output-scope-compose-recover-and-bundle-schema-api-test
  (let [orig-cli "feature      stage   enabled\nshell_tool   beta    false\nhooks_v2     stable  true\n"
        changed-unselected "feature      stage   enabled\nshell_tool   beta    true\nhooks_v2     stable  false\n"
        changed-selected "feature      stage   enabled\nshell_tool   prod    HOST_LOCAL_ONLY\nhooks_v2     stable  HOST_LOCAL_ONLY\n"
        scope {:kind :columns
               :delimiter :whitespace
               :header_row true
               :columns ["feature" "stage"]
               :key_column "feature"
               :row_key "shell_tool"}
        pinned (:hashes (:value (anchor/resolve-anchor orig-cli {:output_scope scope})))
        proj {:sources {:schema_version 1
                        :sources {"cli-features"
                                  {:path "snapshots/features.txt"
                                   :output_scope scope
                                   :witness {:witness_id "w-cli"
                                             :kind :local_cli
                                             :command ["tool" "features" "list"]}}}}
              :document {:id "cli-doc"
                         :nodes [{:id "sec-1"
                                  :title "Features"
                                  :children [{:id "claim-1"
                                              :body "Feature row: {{ref:c-shell}}."
                                              :verification_status :verified
                                              :citations [{:id "c-shell"
                                                           :source_id "cli-features"
                                                           :mode :transclude
                                                           :span {:exact "shell_tool beta"
                                                                  :match_mode :raw_markdown}
                                                           :hashes pinned}]}]}]}}]
    (testing "compose transcludes scoped projection and verify reports ambient_update when unselected column flips"
      (let [verify-res (api/verify proj {:strict? true
                                         :source-store {"cli-features" {"snapshots/features.txt" changed-unselected}}})
            build-res (api/build proj {:source-store {"cli-features" {"snapshots/features.txt" changed-unselected}}})]
        (is (result/ok? verify-res) (pr-str verify-res))
        (is (= 0 (get-in verify-res [:value :exit_code])))
        (is (= :ambient_update (get-in verify-res [:value :drift :results 0 :status])))
        (is (result/ok? build-res) (pr-str build-res))
        (is (string/includes? (get-in build-res [:value :files "output.md"])
                              "Feature row: shell_tool beta."))))

    (testing "recover proposes candidates strictly from projected scoped text when selected column drifts"
      (let [rec-res (api/recover proj {:source-store {"cli-features" {"snapshots/features.txt" changed-selected}}})]
        (is (result/ok? rec-res) (pr-str rec-res))
        (let [cand (get-in rec-res [:value :proposals 0 :candidates 0])]
          (is (= "shell_tool prod" (get-in cand [:span :exact])))
          (is (not (string/includes? (pr-str cand) "HOST_LOCAL_ONLY")))
          (is (= (hash/sha256-string changed-selected)
                 (get-in cand [:hashes :file_sha256])))
          (is (= (hash/sha256-string "shell_tool prod")
                 (get-in cand [:hashes :quote_sha256]))))))

    (testing "api/bundle-schema resolves JSON string or map inputs cleanly"
      (let [template "{\"$schema\":\"https://json-schema.org/draft/2020-12/schema\",\"type\":\"object\",\"properties\":{\"citation\":{\"$ref\":\"urn:citena:schema:defs#/$defs/citena.Citation\"}},\"additionalProperties\":false}"
            res (api/bundle-schema template)]
        (is (result/ok? res) (pr-str res))
        (is (= "#/$defs/citena.Citation"
               (get-in res [:value :schema "properties" "citation" "$ref"])))
        (is (contains? (get-in res [:value :schema "$defs"]) "citena.Citation"))))))

(deftest api-synth-plan-and-lock-in-memory-test
  (let [proj {:document {:schema_version 1
                         :id "synth-doc"
                         :nodes [{:id "s1"
                                  :kind :synthesize
                                  :title "Summary"
                                  :prompt "Summarize rule."
                                  :model "mock-model"
                                  :children [{:id "leaf-1"
                                              :kind :prose
                                              :body "Keep builds deterministic."}]}]}}
        plan-res (api/synth-plan proj)
        lock-res (api/synth-lock proj
                                 {:synthesizer (fn [{:keys [node-id]}]
                                                 (str "Synthesized " node-id "."))})]
    (is (result/ok? plan-res))
    (is (false? (get-in plan-res [:value :up_to_date?])))
    (is (result/ok? lock-res))
    (is (= ["s1"] (get-in lock-res [:value :updated_ids])))
    (let [locked-proj (assoc proj :synth-lock (get-in lock-res [:value :lock]))
          verify-res (api/verify locked-proj)
          build-res (api/build locked-proj)]
      (is (result/ok? verify-res))
      (is (true? (get-in verify-res [:value :passed])))
      (is (result/ok? build-res))
      (is (string/includes? (get-in build-res [:value :files "output.md"])
                            "Synthesized s1."))
      (is (= (:value (synth/canonical-lock-yaml (get-in lock-res [:value :lock])))
             (get-in lock-res [:value :lock-yaml]))))))

(deftest api-review-regressions-test
  (let [shared-md "# Shared\n\nAlpha excerpt one. Beta excerpt two.\n"
        c {:kind :heading_section :heading_path ["shared"]}
        s1 {:exact "Alpha excerpt one" :match_mode :raw_markdown}
        s2 {:exact "Beta excerpt two" :match_mode :raw_markdown}
        h1 (:hashes (:value (anchor/resolve-anchor shared-md {:container c :span s1})))
        h2 (:hashes (:value (anchor/resolve-anchor shared-md {:container c :span s2})))
        proj {:sources {:schema_version 1
                        :sources {"shared-src" {:witness {:witness_id "w-sh"
                                                          :kind :vcs_file
                                                          :repo "https://example.org/org/repo.git"
                                                          :rev "0123456789abcdef"
                                                          :path "shared.md"}
                                                :container c
                                                :span s1
                                                :hashes h1}}}
              :document {:schema_version 1
                         :id "shared-doc"
                         :nodes [{:id "n1"
                                  :kind :prose
                                  :verification_status :verified
                                  :citations [{:id "c-alpha"
                                               :source_id "shared-src"
                                               :mode :transclude}
                                              {:id "c-beta"
                                               :source_id "shared-src"
                                               :span s2
                                               :hashes h2
                                               :mode :transclude}]
                                  :body "First={{ref:c-alpha}}; Second={{ref:c-beta}}."}]}}
        store {"shared-src" {"shared.md" shared-md}}]
    (testing "two :transclude citations sharing source_id with distinct :span overlays resolve independently"
      (let [res (api/build proj {:source-store store})]
        (is (result/ok? res))
        (is (string/includes? (get-in res [:value :files "output.md"])
                              "First=Alpha excerpt one; Second=Beta excerpt two."))))

    (testing "containment ex-info returns citena.result error in synth-plan, synth-lock, and provenance"
      (let [throwing-store (fn [_]
                             (throw (ex-info "Escaped root"
                                             {:citena/containment-error
                                              (result/error :sources/path-escape "Escaped root")})))
            plan-res (api/synth-plan proj {:source-store throwing-store})
            lock-res (api/synth-lock proj {:source-store throwing-store
                                           :synthesizer (fn [_] "ok")})
            prov-res (api/provenance proj {:query :report :source-store throwing-store})]
        (is (result/err? plan-res))
        (is (= :sources/path-escape (-> plan-res :errors first :code)))
        (is (result/err? lock-res))
        (is (= :sources/path-escape (-> lock-res :errors first :code)))
        (is (result/err? prov-res))
        (is (= :sources/path-escape (-> prov-res :errors first :code)))))

    (testing "document node id manifest colliding with standalone citations returns error"
      (let [colliding {:citations {:schema_version 1
                                   :citations [{:source_id "shared-src"
                                                :mode :diverge}]}
                       :sources (:sources proj)
                       :document {:schema_version 1
                                  :id "collide"
                                  :nodes [{:id "manifest"
                                           :kind :prose
                                           :body "Colliding id."}]}}
            res (api/load-project colliding)]
        (is (result/err? res))
        (is (= :api/manifest-id-collision (-> res :errors first :code)))))

    (testing "ensure-loaded re-validates when :strict? escalates from false to true"
      (let [uncited-verified {:document {:schema_version 1
                                         :id "strict-doc"
                                         :nodes [{:id "v1"
                                                  :kind :prose
                                                  :verification_status :verified
                                                  :body "No citations."}]}}
            loaded (api/load-project uncited-verified {:strict? false})
            escalated (api/verify (:value loaded) {:strict? true})]
        (is (result/ok? loaded))
        (is (result/err? escalated))))

    (testing "parent :unverified status with cited child is not stripped"
      (let [parent-unverified {:sources (:sources proj)
                               :document {:schema_version 1
                                          :id "parent-doc"
                                          :nodes [{:id "sec-1"
                                                   :kind :section
                                                   :title "Parent"
                                                   :verification_status :unverified
                                                   :children [{:id "child-1"
                                                               :kind :prose
                                                               :verification_status :verified
                                                               :citations [{:source_id "shared-src"
                                                                            :mode :diverge}]
                                                               :body "Cited child."}]}]}}
            loaded (api/load-project parent-unverified {:strict? true})]
        (is (result/ok? loaded))
        (is (= :unverified (get-in loaded [:value :graph :nodes "sec-1" :verification_status])))))

    (testing "private paths in free-text fields (including :claim) are scrubbed uniformly"
      (let [secret-path "/tmp/ultra-secret-guidance.md"
            secret-md "# Secret\n\nPrivate note body.\n"
            sc {:kind :heading_section :heading_path ["secret"]}
            ss {:exact "Private note body" :match_mode :raw_markdown}
            sh (:hashes (:value (anchor/resolve-anchor secret-md {:container sc :span ss})))
            priv-proj {:sources {:schema_version 1
                                 :sources {"priv-src" {:witness {:witness_id "w-priv"
                                                                 :kind :local_file
                                                                 :path secret-path}
                                                       :container sc
                                                       :span ss
                                                       :hashes sh}}}
                       :document {:schema_version 1
                                  :id "priv-doc"
                                  :nodes [{:id "syn-priv"
                                           :kind :synthesize
                                           :title (str "Summary of " secret-path)
                                           :prompt (str "Check " secret-path)
                                           :model "mock"
                                           :children [{:id "c-priv"
                                                       :kind :prose
                                                       :title (str "Rule from " secret-path)
                                                       :verification_status :verified
                                                       :citations [{:source_id "priv-src"
                                                                    :mode :diverge
                                                                    :notes (str "See " secret-path)}]
                                                       :body "Public rule summary."}]}]}}
            priv-store {"priv-src" {secret-path secret-md}}
            drifted-store {"priv-src" {secret-path "# Secret\n\nChanged private body.\n"}}
            pairs-res (api/pairs priv-proj)
            clusters-res (api/provenance priv-proj {:query :clusters})
            blast-res (api/provenance priv-proj {:query :blast-radius :target "priv-src"})
            report-res (api/provenance priv-proj {:query :report})
            verify-res (api/verify priv-proj {:source-store priv-store})
            drift-res (api/drift priv-proj {:source-store drifted-store})
            recover-res (api/recover priv-proj {:source-store drifted-store})
            plan-res (api/synth-plan priv-proj {:source-store priv-store})
            lock-res (api/synth-lock priv-proj {:source-store priv-store
                                                :synthesizer (fn [_] "Clean summary.")})]
        (doseq [[label res] [["pairs" pairs-res]
                             ["clusters" clusters-res]
                             ["blast-radius" blast-res]
                             ["report" report-res]
                             ["verify" verify-res]
                             ["drift" drift-res]
                             ["recover" recover-res]
                             ["synth-plan" plan-res]
                             ["synth-lock" lock-res]]]
          (is (result/ok? res) label)
          (is (not (string/includes? (pr-str (:value res)) secret-path))
              (str "Leaked secret path in " label)))
        (is (some #(string/includes? (str (:notes %)) "[redacted-local-file]")
                  (get-in pairs-res [:value :pairs])))
        (is (= {:claim "Derived from [redacted-local-file]"}
               (privacy/scrub-private-strings {:claim (str "Derived from " secret-path)}
                                              [secret-path]
                                              "[redacted-local-file]")))))))

(deftest api-watch-validation-graph-only-public-only-and-unused-witnesses-test
  (let [base-proj {:sources {:schema_version 1
                             :sources {"web-used" {:witness {:witness_id "w-web"
                                                             :kind :web_doc
                                                             :url "https://example.org/spec"}}
                                       "cli-unused" {:witness {:witness_id "w-cli"
                                                               :kind :local_cli
                                                               :command ["git" "--version"]}}}}
                   :citations {:schema_version 1
                               :citations [{:source_id "web-used" :mode :cite}]}}]
    (testing "fails closed on invalid watch.yaml sibling keys, misspelled keys, and malformed globs"
      (is (result/err? (api/load-project {:raw-files {"watch.yaml" "watch:\n  - patterns:\n      - '*.md'\nextra: true\n"}})))
      (is (result/err? (api/load-project {:raw-files {"watch.yaml" "- source: web-used\n  pattern:\n    - '*.md'\n"}})))
      (is (result/err? (api/load-project {:raw-files {"watch.yaml" ""}})))
      (let [bad-glob (api/load-project {:raw-files {"watch.yaml" "schema_version: 1\nwatch:\n  - source_id: web-used\n    patterns:\n      - 'docs/[unclosed.md'\n"}})]
        (is (result/err? bad-glob))
        (is (= :watch/invalid-glob (-> bad-glob :errors first :code)))
        (is (= [:watch 0 :patterns 0] (-> bad-glob :errors first :path))))
      (is (result/ok? (api/load-project {:raw-files {"watch.yaml" "schema_version: 1\nwatch:\n  - source_id: web-used\n    patterns:\n      - 'docs/**/*.md'\n"}}))))

    (testing "witnesses referenced via ledger witness_ids, doc-level citations, excerpt :source_id, and bibliographic :witness_id are not flagged unused"
      (let [rich-proj {:sources {:schema_version 1
                                 :sources {"src-ledger" {:witness {:witness_id "w-ledger"
                                                                   :kind :local_cli
                                                                   :command ["true"]}}
                                           "src-doc" {:witness {:witness_id "w-doc"
                                                                :kind :web_doc
                                                                :url "https://example.org/doc"}}
                                           "src-excerpt" {:witness {:witness_id "w-excerpt"
                                                                    :kind :web_doc
                                                                    :url "https://example.org/ex"}}
                                           "src-bib" {:witness {:witness_id "w-bib"
                                                                :kind :bibliographic
                                                                :title "Book"}}}}
                       :ledgers [{:schema_version 1
                                  :entries [{:observed_at "2026-01-01"
                                             :outcome :confirmed
                                             :artifact_hashes {"a" (hash/sha256-string "ok")}
                                             :witness_ids ["w-ledger"]}]}]
                       :ir {:schema_version 1
                            :id "rich-doc"
                            :citations [{:source_id "src-doc" :mode :cite}]
                            :nodes [{:id "ex1"
                                     :kind :excerpt
                                     :source_id "src-excerpt"
                                     :quote "hello"}
                                    {:id "bib1"
                                     :kind :bibliographic
                                     :witness_id "w-bib"}]}}
            strict-res (api/verify rich-proj {:skip-drift? true :strict? true})]
        (is (result/ok? strict-res))
        (is (true? (get-in strict-res [:value :passed])))
        (is (empty? (get-in strict-res [:value :unused_witnesses])))))

    (testing ":skip-drift? / :graph-only? validates unanchored registries and surfaces unused witnesses"
      (let [non-strict (api/verify base-proj {:skip-drift? true :strict? false})
            strict (api/verify base-proj {:graph-only? true :strict? true})]
        (is (result/ok? non-strict))
        (is (true? (get-in non-strict [:value :passed])))
        (is (true? (get-in non-strict [:value :drift_skipped])))
        (is (= ["cli-unused"] (mapv :source_id (get-in non-strict [:value :unused_witnesses]))))
        (is (result/ok? strict))
        (is (false? (get-in strict [:value :passed])))
        (is (some #{:unused_witnesses} (get-in strict [:value :failures])))))

    (testing ":public-only? accepts public witnesses and rejects local_file or non-public witnesses via unified policy_findings"
      (let [ok-res (api/verify base-proj {:skip-drift? true :strict? false :public-only? true})
            priv-proj (assoc-in base-proj [:sources :sources "local-bad"]
                                {:witness {:witness_id "w-local"
                                           :kind :local_file
                                           :path "/secret/notes.md"}})
            bad-res (api/verify priv-proj {:skip-drift? true :public-only? true})]
        (is (result/ok? ok-res))
        (is (true? (get-in ok-res [:value :passed])))
        (is (result/ok? bad-res))
        (is (false? (get-in bad-res [:value :passed])))
        (is (= 1 (get-in bad-res [:value :exit_code])))
        (is (some #(= :policy/non-public-witness (:code %))
                  (get-in bad-res [:value :policy_findings])))
        (is (not (string/includes? (pr-str (:value bad-res)) "/secret/notes.md")))))))

(deftest api-recover-respects-check-mode-and-base-profile-css-validation-test
  (let [doc "# Guide\n\nAlpha pinned quote.\n"
        c {:kind :paragraph :heading_path ["guide"] :index 0}
        s {:exact "Alpha pinned quote" :match_mode :raw_markdown}
        h (:hashes (:value (anchor/resolve-anchor doc {:container c :span s})))
        corrupt-h (assoc h :quote_sha256 (str "sha256:" (apply str (repeat 64 "0"))))
        proj {:defaults {:drift {:check_mode "full"}}
              :sources {:schema_version 1
                        :sources {"g" {:witness {:witness_id "w-g"
                                                 :kind :vcs_file
                                                 :repo "https://example.org/r.git"
                                                 :rev "0123456789abcdef"
                                                 :path "guide.md"}}}}
              :citations {:schema_version 1
                          :verification_status :verified
                          :citations [{:source_id "g"
                                       :mode :cite
                                       :container c
                                       :span s
                                       :hashes corrupt-h}]}}
        rec-res (api/recover proj {:source-store {"g" {"guide.md" doc}}})
        bad-base-proj (assoc-in proj [:defaults :drift :profiles]
                                {"bad-site" {"html_exclude" ["div:contains(bad)"]}})
        bad-load (api/load-project bad-base-proj)]
    (is (result/ok? rec-res) (pr-str rec-res))
    (is (= 1 (count (get-in rec-res [:value :proposals]))))
    (is (result/err? bad-load))
    (is (= :schema/invalid-css-selector (-> bad-load :errors first :code)))))

(deftest load-project-rejects-literal-false-artifacts-test
  (doseq [k [:sources :citations :watch]]
    (testing (str "literal false on " k " fails closed with schema error")
      (let [res (api/load-project {k false})]
        (is (result/err? res) (pr-str res))
        (is (= :schema/invalid (-> res :errors first :code)))
        (is (= [k] (-> res :errors first :path)))))))

(deftest transclude-overlay-errors-fail-closed-test
  (testing "api/compose propagates merge-source-overlay errors instead of swallowing them"
    (let [doc "# Guide\n\nAlpha pinned quote.\n"
          proj {:sources {:schema_version 1
                          :sources {"g" {:witness {:witness_id "w-g"
                                                   :kind :vcs_file
                                                   :repo "https://example.org/r.git"
                                                   :rev "0123456789abcdef"
                                                   :path "guide.md"}}}}
                :ir {:schema_version 1
                     :id "demo"
                     :nodes [{:id "n1"
                              :kind :prose
                              :body "Quote: {{ref:c1}}."
                              :citations [{:id "c1"
                                           :source_id "g"
                                           :mode :transclude
                                           :check_policy {:ignore_spans [{:start "(" :end ")" :max_chars 9999}]}}]}]}}
          res (api/compose proj {:source-store {"g" {"guide.md" doc}}})]
      (is (result/err? res) (pr-str res))
      (is (= :policy/ignore-span-max-chars-exceeded (-> res :errors first :code))))))
