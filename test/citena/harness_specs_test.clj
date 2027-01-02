(ns citena.harness-specs-test
  (:require
   [cheshire.core :as json]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.schema.harness-specs :as harness-specs]
   [citena.yaml :as yaml]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is testing]]))

(defn- load-fixture-cases
  [filename]
  (let [raw (slurp (io/file "test/fixtures/harness-specs" filename) :encoding "UTF-8")
        parsed (yaml/parse-string raw)]
    (is (result/ok? parsed) (str filename " should parse as valid YAML 1.2"))
    (get-in parsed [:value "cases"])))

(deftest pinned-harness-specs-catalog-test
  (testing "loads pinned agent-harness-specs discovery, lifecycle, and observability vocabularies"
    (is (= 1 (get harness-specs/pinned-specs "schema_version")))
    (is (= "nhooey/agent-harness-specs" (get-in harness-specs/pinned-specs ["source" "repository"])))
    (is (= ["antigravity-cli" "claude-code" "codex" "grok-build" "opencode"]
           harness-specs/canonical-harness-ids))
    (is (contains? (set harness-specs/canonical-discovery-scopes) "scope.personal"))
    (is (contains? (set harness-specs/canonical-discovery-artifact-classes) "artifact.hooks"))
    (is (contains? (set harness-specs/canonical-lifecycle-events) "tool.before_execute"))
    (is (contains? (set harness-specs/canonical-lifecycle-capabilities) "block"))
    (is (contains? (set harness-specs/canonical-observability-signals) "signal.tool_details"))
    (is (true? (harness-specs/valid-root-env-override? "claude-code" "CLAUDE_CONFIG_DIR")))
    (is (false? (harness-specs/valid-root-env-override? "claude-code" "CODEX_HOME")))
    (is (false? (harness-specs/valid-root-env-override? "antigravity-cli" "CLAUDE_CONFIG_DIR")))))

(deftest fixture-driven-valid-harness-experiments-test
  (let [cases (load-fixture-cases "valid-experiments.yaml")]
    (is (seq cases))
    (doseq [{case-name "name" raw-witness "witness"} cases]
      (testing (str "accepts valid fixture case " case-name)
        (let [decoded (schema/decode :citena/Witness raw-witness)
              res (schema/validate :citena/Witness decoded)]
          (is (result/ok? res) (str case-name " failed: " (pr-str res))))))))

(deftest fixture-driven-invalid-harness-experiments-test
  (let [cases (load-fixture-cases "invalid-experiments.yaml")]
    (is (seq cases))
    (doseq [{case-name "name" expected-code "expected_code" raw-witness "witness"} cases]
      (testing (str "rejects invalid fixture case " case-name)
        (let [decoded (schema/decode :citena/Witness raw-witness)
              res (schema/validate :citena/Witness decoded)]
          (is (result/err? res) (str case-name " unexpectedly passed"))
          (is (= (keyword expected-code) (-> res :errors first :code))
              (str case-name " errors: " (pr-str (:errors res)))))))))

(deftest exported-defs-include-canonical-harness-schemas-test
  (let [exported (schema/export-json-schemas)
        defs-doc (json/parse-string (get exported "defs.schema.json"))
        defs (get defs-doc "$defs")]
    (doseq [def-name ["citena.HarnessId"
                      "citena.HarnessDiscoveryArtifactClass"
                      "citena.HarnessDiscoveryScope"
                      "citena.HarnessLifecycleEvent"
                      "citena.HarnessLifecycleCapability"
                      "citena.HarnessHookMode"
                      "citena.HarnessObservabilitySignal"
                      "citena.HarnessMetadata"
                      "citena.HarnessRef"]]
      (is (contains? defs def-name) (str "missing exported definition " def-name)))
    (is (= harness-specs/canonical-harness-ids
           (get-in defs ["citena.HarnessId" "enum"])))
    (is (= harness-specs/canonical-discovery-scopes
           (get-in defs ["citena.HarnessDiscoveryScope" "enum"])))
    (is (= harness-specs/canonical-lifecycle-events
           (get-in defs ["citena.HarnessLifecycleEvent" "enum"])))))
