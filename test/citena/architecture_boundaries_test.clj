(ns citena.architecture-boundaries-test
  "Automated namespace-DAG architecture tests enforcing Citena's four-boundary
  Lean-style layering:

    1. :kernel      (evidence, hashing, parsers, W3C anchors, drift, snapshot, watch)
    2. :epistemic   (epistemic graph validation, ground-closure, breadcrumbs, queries)
    3. :composition (document IR, rationale, frontends, deterministic composition)
    4. :view-model  (derived view-model.json projection)
    5. :emitter     (Markdown, provenance, rationale, HTML emitters)
    6. :api         (pure public library facade)
    7. :shell / :cli (thin imperative I/O shell and CLI)

  Parses every `(ns ...)` form under `src/citena/` and fails on any upward or
  cyclic import or any unclassified namespace."
  (:require
   [citena.dag :as dag]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]])
  (:import
   (java.io PushbackReader)))

(def ^:private exact-layer-map
  {;; Layer 1: Evidence / Anchor / Drift Kernel + pure foundation primitives
   'citena.result :kernel
   'citena.dag :kernel
   'citena.path :kernel
   'citena.yaml :kernel
   'citena.defaults :kernel
   'citena.utf8 :kernel
   'citena.hash :kernel
   'citena.markdown :kernel
   'citena.markdown.commonmark :kernel
   'citena.html :kernel
   'citena.json-parser :kernel
   'citena.cli-scope :kernel
   'citena.parser :kernel
   'citena.provider :kernel
   'citena.privacy :kernel
   'citena.policy :kernel
   'citena.routes :kernel
   'citena.anchor :kernel
   'citena.source-cache :kernel
   'citena.watch :kernel
   'citena.drift :kernel
   'citena.snapshot :kernel
   'citena.pin :kernel
   'citena.recovery :kernel
   'citena.ledger :kernel

   ;; Layer 2: Epistemic Graph (plus internal delegation facades)
   'citena.graph :epistemic
   'citena.graph.query :epistemic

   ;; Layer 2b: Document IR, Frontends, Rationale, Composition
   'citena.ir :composition
   'citena.rationale :composition
   'citena.compose :composition
   'citena.frontend :composition

   ;; Layer 3: Derived View Model
   'citena.view-model :view-model

   ;; Layer 4: Pluggable Emitters
   'citena.emit :emitter

   ;; Layer 5: Pure Public API Facade
   'citena.api :api

   ;; Layer 6: CLI entry point
   'citena.cli :cli})

(def ^:private prefix-layer-rules
  [["citena.schema" :kernel]
   ["citena.kernel." :kernel]
   ["citena.normalizer" :kernel]
   ["citena.epistemic." :epistemic]
   ["citena.frontends." :composition]
   ["citena.view-model." :view-model]
   ["citena.emit." :emitter]
   ["citena.shell." :shell]
   ["citena.cli." :cli]])

(def ^:private allowed-dependencies
  {:kernel #{:kernel}
   :epistemic #{:kernel :epistemic}
   :composition #{:kernel :epistemic :composition}
   :view-model #{:kernel :epistemic :composition :view-model}
   :emitter #{:kernel :epistemic :composition :view-model :emitter}
   :api #{:kernel :epistemic :composition :view-model :emitter :api}
   :shell #{:kernel :epistemic :composition :view-model :emitter :api :shell}
   :cli #{:kernel :epistemic :composition :view-model :emitter :api :shell :cli}})

(defn classify-namespace
  "Assigns a Citena architecture layer keyword to namespace symbol `ns-sym`, or
  returns `nil` when unclassified."
  [ns-sym]
  (or (get exact-layer-map ns-sym)
      (let [s (name ns-sym)]
        (some (fn [[prefix layer]]
                (when (or (= s prefix) (string/starts-with? s prefix))
                  layer))
              prefix-layer-rules))))

(defn- expand-require-spec
  [spec]
  (cond
    (symbol? spec) [spec]
    (vector? spec) (let [head (first spec)]
                     (if (and (symbol? head)
                              (some #(or (vector? %) (symbol? %)) (rest spec))
                              (not (some keyword? (rest spec))))
                       (mapv #(symbol (str head "." (if (vector? %) (first %) %)))
                             (rest spec))
                       [head]))
    (list? spec) (let [prefix (first spec)]
                   (mapv #(symbol (str prefix "." (if (vector? %) (first %) %)))
                         (rest spec)))
    :else []))

(defn- parse-ns-form
  [form]
  (when (and (list? form) (= 'ns (first form)))
    (let [ns-sym (second form)
          reqs (->> (drop 2 form)
                    (filter #(and (list? %) (contains? #{:require :use} (first %))))
                    (mapcat #(mapcat expand-require-spec (rest %)))
                    (filter #(and (symbol? %)
                                  (string/starts-with? (name %) "citena.")))
                    distinct
                    sort
                    vec)]
      [ns-sym reqs])))

(defn read-source-ns-graph
  "Parses every `(ns ...)` form under `src-dir` with `*read-eval*` disabled and
  returns a sorted map `{ns-sym [citena-dep-syms...]}`."
  [src-dir]
  (binding [*read-eval* false]
    (into (sorted-map)
          (keep (fn [^java.io.File f]
                  (when (and (.isFile f) (string/ends-with? (.getName f) ".clj"))
                    (with-open [r (PushbackReader. (io/reader f :encoding "UTF-8"))]
                      (parse-ns-form (read r))))))
          (file-seq (io/file src-dir)))))

(defn find-boundary-violations
  "Inspects `{ns-sym [dep-syms...]}` against `classify-namespace` and
  `allowed-dependencies`, returning `{:unclassified [...] :violations [...]
  :cycles [...]}`."
  [ns-graph]
  (let [all-syms (sort (into (set (keys ns-graph)) (mapcat val ns-graph)))
        unclassified (filterv #(nil? (classify-namespace %)) all-syms)
        violations (into []
                         (for [[from-ns deps] (sort-by key ns-graph)
                               :let [from-layer (classify-namespace from-ns)
                                     allowed (get allowed-dependencies from-layer)]
                               :when (some? from-layer)
                               to-ns deps
                               :let [to-layer (classify-namespace to-ns)]
                               :when (and (some? to-layer)
                                          (not (contains? allowed to-layer)))]
                           {:from from-ns
                            :from-layer from-layer
                            :to to-ns
                            :to-layer to-layer}))
        cycles (dag/find-cycles (update-vals ns-graph #(mapv str %)))]
    {:unclassified unclassified
     :violations violations
     :cycles cycles}))

(deftest citena-source-namespace-boundaries-test
  (let [ns-graph (read-source-ns-graph "src/citena")
        {:keys [unclassified violations cycles]} (find-boundary-violations ns-graph)]
    (testing "every namespace in src/citena/ is explicitly assigned an architecture layer"
      (is (seq ns-graph))
      (is (contains? ns-graph 'citena.kernel.overlay))
      (is (contains? ns-graph 'citena.kernel.anchor))
      (is (contains? ns-graph 'citena.kernel.drift))
      (is (contains? ns-graph 'citena.normalizer))
      (is (contains? ns-graph 'citena.epistemic.graph))
      (is (contains? ns-graph 'citena.epistemic.query))
      (is (contains? ns-graph 'citena.view-model))
      (is (contains? ns-graph 'citena.emit.citations-md))
      (is (contains? ns-graph 'citena.emit.html))
      (is (contains? ns-graph 'citena.shell.view-cache))
      (is (contains? ns-graph 'citena.shell.http-server))
      (is (contains? ns-graph 'citena.shell.normalizer-cmd))
      (is (contains? ns-graph 'citena.cli.render))
      (is (= :kernel (classify-namespace 'citena.normalizer)))
      (is (= :emitter (classify-namespace 'citena.emit.citations-md)))
      (is (= :emitter (classify-namespace 'citena.emit.html)))
      (is (= :shell (classify-namespace 'citena.shell.http-server)))
      (is (= :shell (classify-namespace 'citena.shell.normalizer-cmd)))
      (is (= :cli (classify-namespace 'citena.cli.render)))
      (is (empty? unclassified)
          (str "Unclassified namespaces under src/citena/: " (pr-str unclassified))))

    (testing "citena.emit.citations-md and citena.emit.html are pure view-model emitters with zero epistemic, composition, or shell imports"
      (doseq [emitter-ns ['citena.emit.citations-md 'citena.emit.html]]
        (let [deps (set (get ns-graph emitter-ns))
              forbidden-layers #{:epistemic :composition :shell :cli :api}
              bad-deps (filterv #(contains? forbidden-layers (classify-namespace %)) deps)]
          (is (empty? bad-deps)
              (str emitter-ns " must consume only :citena/ViewModel data structures, found imports: "
                   (pr-str bad-deps)))
          (is (not-any? #(string/starts-with? (name %) "citena.kernel.") deps)))))

    (testing "src/citena/ namespace dependency graph is strictly acyclic"
      (is (empty? cycles)
          (str "Namespace import cycles detected: " (pr-str cycles))))

    (testing "zero upward imports violate the four-boundary Lean-style hierarchy"
      (is (empty? violations)
          (str "Architecture boundary violations detected: " (pr-str violations))))))

(deftest boundary-validator-catches-upward-imports-test
  (testing "kernel importing epistemic, composition, view-model, emitter, shell, or cli is rejected"
    (let [bad-graph {'citena.kernel.drift ['citena.epistemic.graph
                                           'citena.compose
                                           'citena.view-model
                                           'citena.emit.provenance
                                           'citena.cli]
                     'citena.drift ['citena.ir 'citena.shell.fs]}
          {:keys [violations]} (find-boundary-violations bad-graph)]
      (is (= 7 (count violations)))
      (is (every? #(= :kernel (:from-layer %)) violations))))

  (testing "epistemic importing composition, view-model, emitter, or cli is rejected"
    (let [bad-graph {'citena.epistemic.query ['citena.view-model
                                              'citena.emit.provenance
                                              'citena.compose
                                              'citena.cli]}
          {:keys [violations]} (find-boundary-violations bad-graph)]
      (is (= 4 (count violations)))
      (is (every? #(= :epistemic (:from-layer %)) violations))))

  (testing "view-model importing emitter and api importing shell are rejected"
    (let [bad-graph {'citena.view-model ['citena.emit.markdown]
                     'citena.api ['citena.shell.fs]}
          {:keys [violations]} (find-boundary-violations bad-graph)]
      (is (= [{:from 'citena.api :from-layer :api :to 'citena.shell.fs :to-layer :shell}
              {:from 'citena.view-model :from-layer :view-model :to 'citena.emit.markdown :to-layer :emitter}]
             violations)))))
