(ns citena.ir-test
  (:require
   [citena.frontends.yaml-tree :as yaml-tree]
   [citena.ir :as ir]
   [citena.result :as result]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is testing]]))

(defn- load-fixture
  [name]
  (slurp (io/file "test/fixtures/ir" name) :encoding "UTF-8"))

(def ^:private linter-leaf-handlers
  {:linter_rule
   {:schema [:map {:closed true}
             [:rule_name [:string {:min 1}]]
             [:severity {:optional true} [:enum "error" "warn" "info"]]]
    :render-markdown (fn [node _ctx]
                       (str "- Enforce `" (:rule_name node) "`."))}})

(deftest minimal-metadata-hybrid-b-fixture-test
  (let [res (yaml-tree/parse-string (load-fixture "minimal.yaml"))]
    (is (result/ok? res))
    (let [doc (:value res)
          sec (first (:nodes doc))
          rule (first (:children sec))]
      (is (= 1 (:schema_version doc)))
      (is (= :section (:kind sec)))
      (is (= "intro" (:id sec)))
      (is (= :prose (:kind rule)))
      (is (= "rule-pure-core" (:id rule))))))

(deftest code-span-and-fenced-code-slot-preservation-test
  (let [res (yaml-tree/parse-string (load-fixture "code-spans.yaml"))]
    (is (result/ok? res) (pr-str res))
    (let [node (get-in (:value res) [:nodes 0 :children 0])]
      (is (= ["real-quote"] (:slots node))))))

(deftest extension-leaf-handler-validation-and-inheritance-test
  (testing "rejects unregistered extension leaf kind"
    (let [res (yaml-tree/parse-string (load-fixture "extension-leaf.yaml"))]
      (is (result/err? res))))

  (testing "accepts registered extension leaf kind and inherits metadata"
    (let [res (yaml-tree/parse-string (load-fixture "extension-leaf.yaml")
                                      {:leaf-handlers linter-leaf-handlers})]
      (is (result/ok? res) (pr-str res))
      (let [leaf (get-in (:value res) [:nodes 0 :children 0])]
        (is (= :linter_rule (:kind leaf)))
        (is (= "ruff/E501" (:rule_name leaf)))
        (is (= :derived (:origin leaf)))
        (is (= ["lint" "python"] (:tags leaf))))))

  (testing "rejects invalid extension leaf payload fields"
    (let [bad-doc {:schema_version 1
                   :nodes [{:id "bad-lint"
                            :kind :linter_rule
                            :rule_name ""
                            :unexpected true}]}
          res (ir/validate bad-doc {:leaf-handlers linter-leaf-handlers})]
      (is (result/err? res))))

  (testing "forbids overriding core node kinds via :leaf-handlers"
    (let [res (ir/validate-leaf-handlers {:prose {:schema [:map]}})]
      (is (result/err? res))
      (is (= :ir/core-leaf-override (-> res :errors first :code))))))

(deftest dangling-slots-duplicate-ids-and-leakage-test
  (testing "rejects dangling {{ref:...}} quote slot"
    (let [res (yaml-tree/parse-string (load-fixture "dangling-slot.yaml"))]
      (is (result/err? res))
      (is (= :ir/dangling-slot (-> res :errors first :code)))))

  (testing "rejects duplicate node IDs across sections"
    (let [res (yaml-tree/parse-string (load-fixture "duplicate-id.yaml"))]
      (is (result/err? res))
      (is (= :ir/duplicate-node-id (-> res :errors first :code)))))

  (testing "rejects inline SHA-256 hash leakage outside code spans"
    (let [res (yaml-tree/parse-string (load-fixture "hash-leakage.yaml"))]
      (is (result/err? res))
      (is (= :ir/inline-hash-leakage (-> res :errors first :code)))))

  (testing "rejects inline maintainer-reason leakage outside code spans"
    (let [res (yaml-tree/parse-string (load-fixture "reason-leakage.yaml"))]
      (is (result/err? res))
      (is (= :ir/inline-reason-leakage (-> res :errors first :code))))))

(deftest ir-frontend-agnostic-direct-validation-test
  (let [direct-ir {:schema_version 1
                   :nodes [{:id "sec-1"
                            :kind :section
                            :title "Direct"
                            :children [{:id "p-1"
                                        :kind :prose
                                        :body "Direct IR works without YAML."}]}]}
        res (ir/validate direct-ir)]
    (is (result/ok? res))))

(deftest yaml-tree-rejects-yaml-aliases-and-merge-keys-test
  (let [bad-yaml "a: &base {id: x, body: hi}\nnodes:\n  - *base\n"
        res (yaml-tree/parse-string bad-yaml)]
    (is (result/err? res))
    (is (some #{:yaml/anchor-forbidden :yaml/alias-forbidden}
              (map :code (:errors res))))))

(deftest html-comment-maintainer-leakage-test
  (testing "rejects standalone HtmlBlock maintainer comment"
    (let [doc {:schema_version 1
               :nodes [{:id "h-block"
                        :kind :prose
                        :body "Visible text.\n\n<!-- maintainer: internal note -->\n"}]}
          res (ir/validate doc)]
      (is (result/err? res))
      (is (= :ir/inline-reason-leakage (-> res :errors first :code)))))

  (testing "rejects inline HtmlInline maintainer comment"
    (let [doc {:schema_version 1
               :nodes [{:id "h-inline"
                        :kind :prose
                        :body "Visible <!-- maintainer: secret --> text."}]}
          res (ir/validate doc)]
      (is (result/err? res))
      (is (= :ir/inline-reason-leakage (-> res :errors first :code)))))

  (testing "rejects multi-line HTML maintainer comment containing >"
    (let [doc {:schema_version 1
               :nodes [{:id "h-multi"
                        :kind :prose
                        :body "<!--\nmaintainer: a > b\nsecret\n-->\n\nSafe prose."}]}
          res (ir/validate doc)]
      (is (result/err? res))
      (is (= :ir/inline-reason-leakage (-> res :errors first :code)))))

  (testing "allows HTML maintainer comments inside fenced code blocks"
    (let [doc {:schema_version 1
               :nodes [{:id "h-code"
                        :kind :prose
                        :body "```html\n<!-- maintainer: example comment -->\n```"}]}
          res (ir/validate doc)]
      (is (result/ok? res) (pr-str res)))))

(deftest yaml-tree-non-vector-tags-and-extension-slots-test
  (testing "returns structured schema error on non-vector tags instead of throwing or splitting strings"
    (doseq [raw ["nodes:\n  - id: n1\n    body: hi\n    tags: 123\n"
                 "nodes:\n  - id: n2\n    body: hi\n    tags: abc\n"]]
      (let [res (yaml-tree/parse-string raw)]
        (is (result/err? res) raw)
        (is (= :schema/invalid (-> res :errors first :code)) raw)
        (is (= [:nodes 0 :tags] (-> res :errors first :path)) raw))))

  (testing "accepts closed payload-only extension leaf with body quote slots"
    (let [handlers {:custom_note
                    {:schema [:map {:closed true}
                              [:body [:string {:min 1}]]
                              [:severity [:enum "info" "warn"]]]
                     :render-markdown (fn [node _ctx] (:body node))}}
          yaml-str (str "citations:\n"
                        "  - id: c-1\n"
                        "    source_id: src-1\n"
                        "    mode: transclude\n"
                        "nodes:\n"
                        "  - id: ext-1\n"
                        "    kind: custom_note\n"
                        "    severity: info\n"
                        "    body: \"See {{ref:c-1}}.\"\n")
          res (yaml-tree/parse-string yaml-str {:leaf-handlers handlers})]
      (is (result/ok? res) (pr-str res))
      (is (= ["c-1"] (get-in (:value res) [:nodes 0 :slots]))))))