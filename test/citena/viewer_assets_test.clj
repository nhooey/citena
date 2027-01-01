(ns citena.viewer-assets-test
  "Verifies that Nix-built static viewer assets (`citena/viewer/viewer.js` and
  `citena/viewer/viewer.css`) resolve cleanly on the classpath when staged, and
  that the standalone viewer fixture validates against Draft 2020-12
  `view-model.schema.json`."
  (:require
   [citena.schema :as schema]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]])
  (:import
   (com.networknt.schema InputFormat SchemaRegistry SpecificationVersion)))

(deftest viewer-fixture-validates-against-view-model-schema-test
  (let [fixture-file (io/file "spec/fixtures/viewer/view-model.valid.json")
        schema-json (get (schema/export-json-schemas) "view-model.schema.json")
        registry (SchemaRegistry/withDefaultDialect SpecificationVersion/DRAFT_2020_12)
        compiled (.getSchema registry ^String schema-json InputFormat/JSON)
        errors (.validate compiled ^String (slurp fixture-file :encoding "UTF-8") InputFormat/JSON)]
    (is (.exists fixture-file))
    (is (empty? errors) (str "Viewer fixture schema errors: " (pr-str errors)))))

(deftest staged-viewer-classpath-resources-test
  (let [require-assets? (= "1" (System/getenv "CITENA_REQUIRE_VIEWER_ASSETS"))
        js-res (io/resource "citena/viewer/viewer.js")
        css-res (io/resource "citena/viewer/viewer.css")]
    (when (or require-assets? (some? js-res) (some? css-res))
      (testing "viewer.js and viewer.css resolve non-nil on the classpath"
        (is (some? js-res) "Expected citena/viewer/viewer.js on classpath")
        (is (some? css-res) "Expected citena/viewer/viewer.css on classpath"))
      (when (and js-res css-res)
        (let [js-text (slurp js-res :encoding "UTF-8")
              css-text (slurp css-res :encoding "UTF-8")]
          (testing "viewer assets are non-empty and free of Nix store paths or CDN URLs"
            (is (> (count js-text) 1000))
            (is (> (count css-text) 200))
            (is (not (string/includes? js-text "/nix/store")))
            (is (not (string/includes? css-text "/nix/store")))
            (is (not (string/includes? js-text "unpkg.com")))
            (is (not (string/includes? js-text "cdn.jsdelivr.net")))
            (is (string/includes? css-text "tailwindcss"))
            (is (string/includes? css-text "bg-slate-50"))))))))
