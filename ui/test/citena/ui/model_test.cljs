(ns citena.ui.model-test
  "Pure ClojureScript unit tests for view-model JSON hydration, combinational
  filtering (`origin × enforcement × drift × section × search`), live facet
  and section counts, URL-state round-tripping, and large-catalog windowing."
  (:require
   ["fs" :as fs]
   ["path" :as path]
   [citena.ui.model :as model]
   [cljs.test :refer [deftest is testing]]
   [clojure.string :as str]))

(defn load-fixture-json
  []
  (let [fixture-path (or (.-CITENA_VIEW_MODEL_FIXTURE js/process.env)
                         (path/resolve (js/process.cwd)
                                       "../spec/fixtures/viewer/view-model.valid.json"))]
    (fs/readFileSync fixture-path "utf8")))

(defn load-fixture-vm
  []
  (let [res (model/parse-view-model-json (load-fixture-json))]
    (assert (:ok res) (str "Fixture failed to parse: " (pr-str res)))
    (:ok res)))

(deftest hydration-and-script-escape-safety-test
  (testing "hydrates spec/fixtures/viewer/view-model.valid.json preserving string pin_cite_cards keys"
    (let [vm (load-fixture-vm)]
      (is (= 1 (:schema_version vm)))
      (is (= 5 (count (:items vm))))
      (is (contains? (:pin_cite_cards vm) "src-rfc"))
      (is (contains? (:pin_cite_cards vm) "src-rfc#range123456"))
      (is (contains? (:pin_cite_cards vm) "src-priv"))
      (is (= "GET is safe." (get-in vm [:pin_cite_cards "src-rfc" :span :exact])))))

  (testing "hydrates </script>-escaped JSON payloads (single-file inline mode)"
    (let [raw-obj #js {:schema_version 1
                       :summary #js {:total 1
                                     :origin #js {:cited 1 :original 0 :uncited 0}
                                     :drift #js {:fresh 1 :ambient_update 0 :context_drift 0 :quote_drift 0 :unanchored 0}
                                     :enforcement #js {:blocking 0 :advisory 0 :prompt_only 1}}
                       :sections #js []
                       :items #js [#js {:id "xss-quote"
                                        :title "Escaped script tag test"
                                        :body "Literal </script><script>alert(1)</script> inside body."
                                        :disposition "included"
                                        :origin "cited"
                                        :ground_witness_ids #js []
                                        :ground_source_ids #js []
                                        :ground_work_ids #js []
                                        :pin_cite_ids #js ["src/with#chars"]
                                        :reasoning_breadcrumbs #js []
                                        :maintainer_reasons #js []
                                        :agent_reasons #js []
                                        :diverge_notes #js []
                                        :rejected_alternatives #js []
                                        :drift_badge #js {:status "fresh" :failed false}
                                        :enforcement_badge #js {:mode "prompt_only" :rule_ids #js [] :stages #js [] :tools #js []}}]
                       :pin_cite_cards #js {"src/with#chars" #js {:pin_cite_id "src/with#chars"
                                                                  :source_id "src/with#chars"
                                                                  :excerpt "</script><img src=x onerror=alert(1)>"}}
                       :ledgers #js []}
          escaped-json (str/replace (js/JSON.stringify raw-obj) "</" "<\\/")
          res (model/parse-view-model-json escaped-json)]
      (is (not (str/includes? escaped-json "</script>")))
      (is (:ok res))
      (is (= "Literal </script><script>alert(1)</script> inside body."
             (get-in res [:ok :items 0 :body])))
      (is (= "</script><img src=x onerror=alert(1)>"
             (get-in res [:ok :pin_cite_cards "src/with#chars" :excerpt])))))

  (testing "returns structured errors as values on empty, malformed, or unsupported JSON"
    (is (= :view-model/empty-json (get-in (model/parse-view-model-json "   ") [:error :code])))
    (is (= :view-model/json-parse-error (get-in (model/parse-view-model-json "{bad") [:error :code])))
    (is (= :view-model/unsupported-schema-version
           (get-in (model/parse-view-model-json "{\"schema_version\":2,\"items\":[]}") [:error :code])))))

(deftest combinational-filtering-and-live-counts-test
  (let [vm (load-fixture-vm)]
    (testing "origin × enforcement × drift × section × search combinations"
      (let [s-cited (model/toggle-origin model/default-filter-state "cited")]
        (is (= ["claim-retry" "claim-cache" "claim-private"]
               (mapv :id (model/filter-items vm s-cited)))))

      (let [s-enforced (model/toggle-enforced-group model/default-filter-state)]
        (is (= ["claim-retry" "pref-style"]
               (mapv :id (model/filter-items vm s-enforced))))
        ;; Toggle again returns to all
        (is (= 5 (count (model/filter-items vm (model/toggle-enforced-group s-enforced))))))

      (let [s-combo (-> model/default-filter-state
                        (model/toggle-origin "cited")
                        (model/toggle-enforcement "blocking")
                        (model/toggle-drift "quote_drift")
                        (model/set-query "rfc clj-kondo"))]
        (is (= ["claim-retry"] (mapv :id (model/filter-items vm s-combo))))
        (is (= 4 (model/active-filter-count s-combo))))

      (let [s-sec-ops (model/set-section model/default-filter-state "sec-ops")]
        (is (= ["claim-private"] (mapv :id (model/filter-items vm s-sec-ops)))))

      (let [s-sec-http (model/set-section model/default-filter-state "sec-http")]
        ;; Includes direct children and nested sec-ops via section_path
        (is (= ["claim-retry" "claim-cache" "claim-private"]
               (mapv :id (model/filter-items vm s-sec-http)))))

      (let [s-iso (model/isolate-origin (model/toggle-origin model/default-filter-state "cited") "original")]
        (is (= #{"original"} (:origins s-iso)))
        (is (= ["pref-style"] (mapv :id (model/filter-items vm s-iso))))
        (is (= #{} (:origins (model/isolate-origin s-iso "original"))))))

    (testing "live cross-filtered facet counts and hierarchical section counts"
      (let [state (model/toggle-origin model/default-filter-state "cited")
            proj (model/project-view vm state)
            [sec-http sec-style] (:sections proj)]
        (is (= 3 (:filtered-count proj)))
        ;; Origin facet ignores own filter so all 3 origins retain full counts
        (is (= {"cited" 3 "original" 1 "uncited" 1} (get-in proj [:facet-counts :origin])))
        ;; Enforcement facet reflects active origin=cited filter
        (is (= {"blocking" 1 "advisory" 0 "prompt_only" 2}
               (get-in proj [:facet-counts :enforcement])))
        (is (= 1 (get-in proj [:facet-counts :enforced_total])))
        ;; Section counts roll up nested children accurately
        (is (= 3 (:matching_count sec-http)))
        (is (= 3 (:total_count sec-http)))
        (is (= 1 (get-in sec-http [:children 0 :matching_count])))
        (is (= 0 (:matching_count sec-style)))
        (is (= 2 (:total_count sec-style)))))))

(deftest url-state-round-trip-test
  (testing "default state serializes to empty string and parses back cleanly"
    (is (= "" (model/filter-state->query-string model/default-filter-state)))
    (is (= model/default-filter-state (model/query-string->filter-state ""))))

  (testing "complex state round-trips deterministically across ?, #, and #? prefixes"
    (let [state (-> model/default-filter-state
                    (model/toggle-origin "uncited")
                    (model/toggle-origin "cited")
                    (model/toggle-enforcement "blocking")
                    (model/toggle-drift "quote_drift")
                    (model/toggle-drift "context_drift")
                    (model/set-query "RFC 9110 & retry")
                    (model/set-section "sec-http")
                    (model/set-diff-mode "side-by-side")
                    (model/toggle-expanded "claim-retry")
                    (model/toggle-expanded "claim-cache"))
          qs (model/filter-state->query-string state)]
      (is (str/includes? qs "origin=cited%2Cuncited"))
      (is (str/includes? qs "diff=side-by-side"))
      (doseq [prefix ["" "?" "#" "#?"]]
        (is (= state (model/query-string->filter-state (str prefix qs)))))))

  (testing "unknown or invalid tokens in URL are safely ignored"
    (let [parsed (model/query-string->filter-state
                  "#origin=cited,bogus&enforcement=unknown&drift=fresh,bad&diff=invalid&extra=1")]
      (is (= #{"cited"} (:origins parsed)))
      (is (= #{} (:enforcements parsed)))
      (is (= #{"fresh"} (:drifts parsed)))
      (is (= "unified" (:diff-mode parsed))))))

(deftest safe-http-url-and-large-catalog-windowing-test
  (testing "safe-http-url rejects javascript: and data: URIs while preserving https/http"
    (is (= "https://example.org/rfc9110" (model/safe-http-url "https://example.org/rfc9110")))
    (is (= "http://example.org/spec" (model/safe-http-url " http://example.org/spec ")))
    (is (nil? (model/safe-http-url "javascript:alert(1)")))
    (is (nil? (model/safe-http-url "data:text/html,<script>alert(1)</script>")))
    (is (nil? (model/safe-http-url "[redacted-local-file]"))))

  (testing "large catalog (1,600 items) projects cleanly with bounded progressive windowing"
    (let [items (mapv (fn [i]
                        {:id (str "item-" i)
                         :title (str "Claim number " i)
                         :disposition "included"
                         :origin (case (mod i 3) 0 "cited" 1 "original" "uncited")
                         :ground_witness_ids []
                         :ground_source_ids []
                         :ground_work_ids []
                         :pin_cite_ids []
                         :reasoning_breadcrumbs []
                         :maintainer_reasons []
                         :agent_reasons []
                         :diverge_notes []
                         :rejected_alternatives []
                         :drift_badge {:status (if (zero? (mod i 5)) "quote_drift" "fresh")
                                       :failed (zero? (mod i 5))}
                         :enforcement_badge {:mode (if (zero? (mod i 4)) "blocking" "prompt_only")
                                             :rule_ids []
                                             :stages []
                                             :tools []}})
                      (range 1600))
          vm {:schema_version 1
              :summary {:total 1600
                        :origin {:cited 534 :original 533 :uncited 533}
                        :drift {:fresh 1280 :ambient_update 0 :context_drift 0 :quote_drift 320 :unanchored 0}
                        :enforcement {:blocking 400 :advisory 0 :prompt_only 1200}}
              :sections []
              :items items
              :pin_cite_cards {}
              :ledgers []}
          proj (model/project-view vm model/default-filter-state)
          proj-more (model/project-view vm (model/show-more model/default-filter-state))
          proj-all (model/project-view vm (model/show-all model/default-filter-state 1600))]
      (is (= 1600 (:total-items proj)))
      (is (= 1600 (:filtered-count proj)))
      (is (= 50 (get-in proj [:window :shown-count])))
      (is (= 1550 (get-in proj [:window :remaining])))
      (is (true? (get-in proj [:window :truncated?])))
      (is (= 100 (get-in proj-more [:window :shown-count])))
      (is (= 1600 (get-in proj-all [:window :shown-count])))
      (is (false? (get-in proj-all [:window :truncated?]))))))
