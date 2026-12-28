(ns citena.frontend-test
  (:require
   [citena.api :as api]
   [citena.cli :as cli]
   [citena.frontend :as frontend]
   [citena.result :as result]
   [citena.yaml :as yaml]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]))

(def ^:private sample-doc-md
  "# Capabilities\n\nSupports deterministic offline verification.\n")

(def ^:private sample-sources-yaml
  "schema_version: 1
sources:
  src-doc:
    path: docs/cap.md
    witness:
      witness_id: w-doc
      kind: local_file
      path: docs/cap.md
")

(def ^:private sample-document-yaml
  "schema_version: 1
id: guide
title: Guide
nodes:
  - id: sec-cap
    kind: section
    title: Capabilities
    children:
      - id: claim-offline
        kind: prose
        body: Offline verification is deterministic.
        origin: original
        disposition: included
        reasons:
          - audience: maintainer
            text: Core guarantee.
")

(defn- harness-specs-frontend
  "Representative custom domain Frontend lowering `harnesses/<h>/<domain>.yaml`
  in-memory authoring files into canonical `sources`, `citations`, and `ir`."
  []
  (reify frontend/Frontend
    (frontend-id [_] :harness-specs)
    (lower-project [_ raw-files _opts]
      (let [entries (->> raw-files
                         (filter (fn [[k _]]
                                   (and (string? k)
                                        (string/starts-with? k "harnesses/")
                                        (string/ends-with? k ".yaml"))))
                         (sort-by key))]
        (if (empty? entries)
          (result/err :harness/empty "No harnesses/<h>/<domain>.yaml files found" [:raw-files])
          (result/let-ok [parsed-entries
                          (result/collect
                           (map (fn [[rel-path content]]
                                  (result/bind
                                   (yaml/parse-string content {:key-fn keyword})
                                   (fn [m]
                                     (if (and (map? m) (:harness m) (:domain m) (vector? (:claims m)))
                                       (result/ok {:path rel-path :data m})
                                       (result/err :harness/invalid-schema
                                                   (str "Invalid harness spec in " rel-path)
                                                   [rel-path])))))
                                entries))]
            (let [sources (into {}
                                (for [{:keys [data]} parsed-entries
                                      [sid sentry] (:sources data)]
                                  [(name sid) sentry]))
                  nodes (mapv (fn [{:keys [data]}]
                                {:id (str (:harness data) "-" (:domain data))
                                 :kind :section
                                 :title (str (:harness data) " / " (:domain data))
                                 :children (mapv (fn [claim]
                                                   {:id (:id claim)
                                                    :kind :prose
                                                    :body (:summary claim)
                                                    :origin :derived
                                                    :disposition :included
                                                    :verification_status :verified
                                                    :citations (:citations claim)})
                                                 (:claims data))})
                              parsed-entries)]
              (result/ok {:sources {:schema_version 1
                                    :sources sources}
                          :ir {:schema_version 1
                               :id "harness-registry"
                               :title "Harness Registry"
                               :nodes nodes}}))))))))

(deftest builtin-frontends-and-equivalence-test
  (testing "built-in registry exposes :yaml-tree and :manifests"
    (let [reg (frontend/default-frontends)]
      (is (= #{:yaml-tree :manifests} (set (keys reg))))
      (is (= :yaml-tree (frontend/frontend-id (:yaml-tree reg))))
      (is (= :manifests (frontend/frontend-id (:manifests reg))))))

  (testing ":yaml-tree frontend lowers raw-files equivalently to direct api/load-project"
    (let [direct-build (api/build {:sources (:value (yaml/parse-string sample-sources-yaml))
                                   :document (:value (yaml/parse-string sample-document-yaml))})
          fe-build (api/build {:raw-files {"sources.yaml" sample-sources-yaml
                                           "document.yaml" sample-document-yaml}}
                              {:frontend :yaml-tree})]
      (is (result/ok? direct-build) (pr-str direct-build))
      (is (result/ok? fe-build) (pr-str fe-build))
      (is (= (:files (:value direct-build))
             (:files (:value fe-build))))))

  (testing ":manifests frontend lowers standalone sources + citations without IR"
    (let [pinned (:citation (:value (api/pin sample-doc-md
                                             {:source_id "src-doc"
                                              :container {:kind :paragraph :heading_path ["capabilities"] :index 0}
                                              :span {:exact "deterministic offline verification" :match_mode :raw_markdown}})))
          cit-yaml (:value (yaml/emit-string {:schema_version 1
                                              :verification_status :verified
                                              :citations [pinned]}))
          v-res (api/verify {:raw-files {"sources.yaml" sample-sources-yaml
                                         "citations.yaml" cit-yaml}}
                            {:frontend :manifests
                             :source-store {"src-doc" {"docs/cap.md" sample-doc-md}}})]
      (is (result/ok? v-res) (pr-str v-res))
      (is (true? (:passed? (:value v-res))))
      (is (= :fresh (get-in v-res [:value :drift :results 0 :status]))))))

(deftest custom-domain-harness-frontend-end-to-end-test
  (let [pinned (:citation (:value (api/pin sample-doc-md
                                           {:source_id "src-private"
                                            :container {:kind :paragraph :heading_path ["capabilities"] :index 0}
                                            :span {:exact "deterministic offline verification" :match_mode :raw_markdown}})))
        harness-yaml (:value (yaml/emit-string
                              {:harness "alpha"
                               :domain "verify"
                               :sources {:src-private {:path "private/cap.md"
                                                       :witness {:witness_id "w-priv"
                                                                 :kind "local_file"
                                                                 :path "private/cap.md"
                                                                 :private true}}}
                               :claims [{:id "alpha-verify-1"
                                         :summary "Alpha supports offline verification."
                                         :citations [pinned]}]}))
        fe (harness-specs-frontend)
        raw-files {"harnesses/alpha/verify.yaml" harness-yaml}
        opts {:frontend :harness-specs
              :frontends {:harness-specs fe}
              :source-store {"src-private" {"private/cap.md" sample-doc-md}}}]
    (testing "custom domain frontend runs end-to-end through verify, drift, and provenance with privacy redaction"
      (let [v-res (api/verify {:raw-files raw-files} opts)
            d-res (api/drift {:raw-files raw-files} opts)
            p-res (api/provenance {:raw-files raw-files} opts)]
        (is (result/ok? v-res) (pr-str v-res))
        (is (true? (:passed? (:value v-res))))
        (is (result/ok? d-res) (pr-str d-res))
        (is (= :fresh (get-in d-res [:value :results 0 :status])))
        (is (result/ok? p-res) (pr-str p-res))
        ;; Privacy redaction still applies unconditionally to custom frontend outputs
        (is (not (string/includes? (:json (:value p-res)) "private/cap.md")))))

    (testing "lowering errors propagate structured :code and source :path without throwing"
      (let [bad-res (api/load-project {:raw-files {"harnesses/alpha/bad.yaml" "harness: alpha\n"}}
                                      {:frontend fe})]
        (is (result/err? bad-res))
        (is (= :harness/invalid-schema (get-in bad-res [:errors 0 :code])))
        (is (= ["harnesses/alpha/bad.yaml"] (get-in bad-res [:errors 0 :path])))))))

(deftest custom-frontend-cannot-bypass-schema-or-cycle-checks-test
  (testing "malformed IR emitted by a custom frontend fails schema validation"
    (let [bad-schema-fe (reify frontend/Frontend
                          (frontend-id [_] :bad-schema)
                          (lower-project [_ _ _]
                            (result/ok {:ir {:schema_version 1
                                             :id "bad"
                                             :nodes [{:id "n1" :kind :unknown_kind}]}})))
          res (api/load-project {:raw-files {"a.yaml" "x: 1"}} {:frontend bad-schema-fe})]
      (is (result/err? res))))

  (testing "cyclic traces_to emitted by a custom frontend fails graph cycle detection"
    (let [cyclic-fe (reify frontend/Frontend
                      (frontend-id [_] :cyclic)
                      (lower-project [_ _ _]
                        (result/ok {:ir {:schema_version 1
                                         :id "cyclic"
                                         :nodes [{:id "a" :kind :prose :body "A" :traces_to ["b"]}
                                                 {:id "b" :kind :prose :body "B" :traces_to ["a"]}]}})))
          res (api/load-project {:raw-files {"a.yaml" "x: 1"}} {:frontend cyclic-fe})]
      (is (result/err? res))
      (is (= :graph/cycle (get-in res [:errors 0 :code]))))))

(deftest cli-frontend-flag-test
  (testing "unknown --frontend fails closed with exit 2 and :frontend/unknown-frontend"
    (let [resp (cli/run-cli ["verify" "--frontend" "nonexistent" "--format" "json"])]
      (is (= 2 (:exit resp)))
      (is (string/includes? (:out resp) "unknown-frontend")))))
