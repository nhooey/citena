(ns citena.ui.render-test
  "UIx component SSR rendering tests (via `uix.dom.server/render-to-static-markup`)
  covering pin-cite hover/focus popovers (W3C selectors + Robust Links + SHA-256
  digests), expandable derivation chains and unified/side-by-side diffs, empty,
  zero-match, redacted, XSS-safe, and large-catalog states."
  (:require
   [citena.ui.app :as app]
   [citena.ui.model :as model]
   [citena.ui.model-test :as model-test]
   [cljs.test :refer [deftest is testing]]
   [clojure.string :as str]
   [uix.core :refer [$]]
   [uix.dom.server :as dom.server]))

(defn- render-viewer
  [props]
  (dom.server/render-to-static-markup ($ app/viewer-shell props)))

(deftest rich-fixture-rendering-pincites-and-derivation-test
  (let [vm (model-test/load-fixture-vm)]
    (testing "renders origin pills, enforcement chips, drift badges, pin-cite cards with Robust Links, and unified diffs"
      (let [state (model/toggle-expanded model/default-filter-state "claim-retry")
            html (render-viewer {:view-model vm
                                 :initial-state state
                                 :force-open-pincites? true})]
        ;; Header & origin buckets
        (is (str/includes? html "Example Engineering Guide"))
        (is (str/includes? html "Personal preference"))
        (is (str/includes? html "Uncited"))
        ;; Enforcement stage/tool/rule chips
        (is (str/includes? html "Blocking"))
        (is (str/includes? html "clj-kondo"))
        (is (str/includes? html "nix-check"))
        (is (str/includes? html "http/retry-idempotent-only"))
        ;; W3C TextQuoteSelector + CssSelector + SHA-256 digest
        (is (str/includes? html "data-selector-type=\"TextQuoteSelector\""))
        (is (str/includes? html "Section 9.2.1: "))
        (is (str/includes? html "data-quote-exact=\"true\">GET is safe.</mark>"))
        (is (str/includes? html "article main"))
        (is (str/includes? html "sha256:dddddddddddd"))
        ;; W3C RangeSelector
        (is (str/includes? html "data-selector-type=\"RangeSelector\""))
        (is (str/includes? html "The no-store response directive"))
        ;; Memento Robust Links attributes + visible live & snapshot actions
        (is (str/includes? html "data-originalurl=\"https://example.org/rfc9110\""))
        (is (str/includes? html "data-versionurl=\"https://archive.example.org/rfc9110\""))
        (is (str/includes? html "data-versiondate=\"2026-04-01\""))
        (is (str/includes? html "Live source"))
        (is (str/includes? html "Archived snapshot (2026-04-01)"))
        ;; Expandable derivation breadcrumbs, relation, warrant, reasons, rejected alternatives, unified diff
        (is (str/includes? html "principle-safe-get"))
        (is (str/includes? html "derives_from"))
        (is (str/includes? html "warrant: editorial"))
        (is (str/includes? html "Safe GET methods allow bounded automatic retries."))
        (is (str/includes? html "Never auto-retry non-idempotent POST requests."))
        (is (str/includes? html "Retry all HTTP methods blindly"))
        (is (str/includes? html "-GET is safe."))
        (is (str/includes? html "+GET is safe and cacheable."))))

    (testing "renders side-by-side excerpt diff when diff-mode is side-by-side"
      (let [state (-> model/default-filter-state
                      (model/toggle-expanded "claim-retry")
                      (model/set-diff-mode "side-by-side"))
            html (render-viewer {:view-model vm
                                 :initial-state state})]
        (is (str/includes? html "data-diff-layout=\"side-by-side\""))
        (is (str/includes? html "Pinned excerpt"))
        (is (str/includes? html "Current excerpt"))))

    (testing "renders redacted witnesses and redacted diffs without leaking raw links"
      (let [state (-> model/default-filter-state
                      (model/set-section "sec-ops")
                      (model/toggle-expanded "claim-private"))
            html (render-viewer {:view-model vm
                                 :initial-state state
                                 :force-open-pincites? true})]
        (is (str/includes? html "Redacted excerpt"))
        (is (str/includes? html "[redacted-local-file]"))
        (is (str/includes? html "Redacted diff"))
        (is (not (str/includes? html "Live source")))))))

(deftest empty-zero-match-xss-and-large-catalog-rendering-test
  (testing "renders empty-catalog state when items is empty"
    (let [empty-vm {:schema_version 1
                    :summary {:total 0
                              :origin {:cited 0 :original 0 :uncited 0}
                              :drift {:fresh 0 :ambient_update 0 :context_drift 0 :quote_drift 0 :unanchored 0}
                              :enforcement {:blocking 0 :advisory 0 :prompt_only 0}}
                    :sections []
                    :items []
                    :pin_cite_cards {}
                    :ledgers []}
          html (render-viewer {:view-model empty-vm})]
      (is (str/includes? html "data-state=\"empty-catalog\""))
      (is (str/includes? html "No provenance items in this view model"))))

  (testing "renders zero-match state with reset button when filters exclude everything"
    (let [vm (model-test/load-fixture-vm)
          state (model/set-query model/default-filter-state "nonexistent-needle-xyz")
          html (render-viewer {:view-model vm :initial-state state})]
      (is (str/includes? html "data-state=\"zero-matches\""))
      (is (str/includes? html "Reset all filters"))))

  (testing "escapes </script><script> payloads safely during React rendering"
    (let [escaped-json (str/replace
                        (js/JSON.stringify
                         #js {:schema_version 1
                              :summary #js {:total 1
                                            :origin #js {:cited 1 :original 0 :uncited 0}
                                            :drift #js {:fresh 1 :ambient_update 0 :context_drift 0 :quote_drift 0 :unanchored 0}
                                            :enforcement #js {:blocking 0 :advisory 0 :prompt_only 1}}
                              :sections #js []
                              :items #js [#js {:id "xss-1"
                                               :title "Script escape check"
                                               :body "</script><script>alert('xss')</script>"
                                               :disposition "included"
                                               :origin "cited"
                                               :ground_witness_ids #js []
                                               :ground_source_ids #js []
                                               :ground_work_ids #js []
                                               :pin_cite_ids #js []
                                               :reasoning_breadcrumbs #js []
                                               :maintainer_reasons #js []
                                               :agent_reasons #js []
                                               :diverge_notes #js []
                                               :rejected_alternatives #js []
                                               :drift_badge #js {:status "fresh" :failed false}
                                               :enforcement_badge #js {:mode "prompt_only" :rule_ids #js [] :stages #js [] :tools #js []}}]
                              :pin_cite_cards #js {}
                              :ledgers #js []})
                        "</"
                        "<\\/")
          vm (:ok (model/parse-view-model-json escaped-json))
          html (render-viewer {:view-model vm})]
      (is (not (str/includes? html "<script>")))
      (is (str/includes? html "&lt;/script&gt;&lt;script&gt;"))))

  (testing "renders 1,550-item catalog cleanly with progressive truncation footer"
    (let [items (mapv (fn [i]
                        {:id (str "large-" i)
                         :title (str "Large catalog item " i)
                         :disposition "included"
                         :origin "cited"
                         :ground_witness_ids []
                         :ground_source_ids []
                         :ground_work_ids []
                         :pin_cite_ids []
                         :reasoning_breadcrumbs []
                         :maintainer_reasons []
                         :agent_reasons []
                         :diverge_notes []
                         :rejected_alternatives []
                         :drift_badge {:status "fresh" :failed false}
                         :enforcement_badge {:mode "prompt_only" :rule_ids [] :stages [] :tools []}})
                      (range 1550))
          vm {:schema_version 1
              :summary {:total 1550
                        :origin {:cited 1550 :original 0 :uncited 0}
                        :drift {:fresh 1550 :ambient_update 0 :context_drift 0 :quote_drift 0 :unanchored 0}
                        :enforcement {:blocking 0 :advisory 0 :prompt_only 1550}}
              :sections []
              :items items
              :pin_cite_cards {}
              :ledgers []}
          html (render-viewer {:view-model vm})]
      (is (str/includes? html "data-state=\"truncated\""))
      (is (str/includes? html "Showing 50 of 1550 matching items"))
      (is (str/includes? html "Show all 1550")))))
