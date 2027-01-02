(ns citena.schema.harness-specs
  "Loads the pinned `agent-harness-specs` projection from
  `resources/citena/harness-specs.json` so canonical `:harness` metadata
  schemas and invariants derive directly from the upstream registry."
  (:require
   [cheshire.core :as json]
   [clojure.java.io :as io]))

(def ^:private harness-specs-resource "citena/harness-specs.json")

(defn- load-pinned-specs
  []
  (if-let [url (io/resource harness-specs-resource)]
    (json/parse-string (slurp url :encoding "UTF-8"))
    (throw (ex-info (str "Missing shipped harness specs resource: " harness-specs-resource)
                    {:resource harness-specs-resource}))))

(def pinned-specs
  "Parsed map of the pinned `agent-harness-specs` projection."
  (load-pinned-specs))

(def canonical-harness-ids
  "Sorted vector of canonical harness identifier strings."
  (vec (get pinned-specs "harnesses")))

(def canonical-discovery-artifact-classes
  "Sorted vector of canonical discovery artifact class IDs."
  (vec (get-in pinned-specs ["discovery" "artifact_classes"])))

(def canonical-discovery-scopes
  "Sorted vector of canonical discovery scope IDs."
  (vec (get-in pinned-specs ["discovery" "scopes"])))

(def canonical-root-env-overrides
  "Map of `{env-var {\"harness\" harness-id \"replaces\" path}}` from discovery specs."
  (get-in pinned-specs ["discovery" "root_env_overrides"]))

(def canonical-lifecycle-events
  "Sorted vector of canonical lifecycle event IDs."
  (vec (get-in pinned-specs ["lifecycle" "events"])))

(def canonical-lifecycle-capabilities
  "Sorted vector of canonical lifecycle capability IDs."
  (vec (get-in pinned-specs ["lifecycle" "capabilities"])))

(def canonical-hook-modes
  "Ordered vector of canonical lifecycle hook mode strings."
  (vec (get-in pinned-specs ["lifecycle" "hook_modes"])))

(def canonical-observability-signals
  "Sorted vector of canonical observability signal IDs."
  (vec (get-in pinned-specs ["observability" "signals"])))

(def harness-metadata
  "Map of `{harness-id {\"display_name\" ... \"vendor\" ... \"domains\" [...]}}`."
  (get pinned-specs "harness_metadata"))

(defn valid-root-env-override?
  "Returns true when `env-var` is a pinned `root_env_overrides` entry belonging
  to canonical `harness-id`."
  [harness-id env-var]
  (= harness-id (get-in canonical-root-env-overrides [env-var "harness"])))
