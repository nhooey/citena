(ns citena.pin-test
  (:require
   [citena.api :as api]
   [citena.drift :as drift]
   [citena.hash :as hash]
   [citena.pin :as pin]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.yaml :as yaml]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]))

(def ^:private sample-md
  (str "# Overview\n\n"
       "First paragraph with repeat word alpha and alpha.\n\n"
       "## Flags\n\n"
       "| Flag | Supported |\n"
       "| --- | --- |\n"
       "| `--strict` | yes |\n"
       "| `--format` | yes |\n"))

(def ^:private sample-html
  (str "<!doctype html><html><body>"
       "<nav>Top nav</nav>"
       "<article class=\"entry\">"
       "<div class=\"copy-button\">Copy</div>"
       "<p>First paragraph of the multi-block quote.</p>"
       "<p>Second paragraph completes the thought.</p>"
       "<time class=\"updated\">Updated 1m ago</time>"
       "</article>"
       "<article class=\"entry\"><p>Secondary entry.</p></article>"
       "</body></html>"))

(def ^:private sample-cli
  (str "feature      stage   enabled\n"
       "shell_tool   stable  true\n"
       "hooks_v2     beta    false\n"))

(deftest inspect-source-modes-test
  (testing "lists addressable Markdown AST containers with previews and digests"
    (let [res (api/inspect-source sample-md {:list-containers? true})]
      (is (result/ok? res))
      (let [v (:value res)]
        (is (= :markdown_document (:mode v)))
        (is (= (hash/sha256-string sample-md) (:file_sha256 v)))
        (is (= (:file_sha256 v) (:snapshot_sha256 v)))
        (is (some #(= :heading_section (:kind %)) (:containers v)))
        (is (some #(= :table (:kind %)) (:containers v))))))

  (testing "lists matched html_element occurrences with per-selector exclude match counts"
    (let [res (api/inspect-source
               sample-html
               {:list-containers? true
                :container {:kind :html_element
                            :selector "article.entry"
                            :exclude [".copy-button" ".updated" ".nonexistent"]}})]
      (is (result/ok? res))
      (let [v (:value res)
            occ1 (first (:occurrences v))]
        (is (= :html_element (:mode v)))
        (is (= 2 (:match_count v)))
        (is (= 1 (:occurrence occ1)))
        (is (true? (:valid occ1)))
        (is (= [{:selector ".copy-button" :matches 1}
                {:selector ".updated" :matches 1}
                {:selector ".nonexistent" :matches 0}]
               (:exclude_counts occ1)))
        (is (= "First paragraph of the multi-block quote.\n\nSecond paragraph completes the thought."
               (:rendered_text occ1))))))

  (testing "previews projected local_cli output_scope slices"
    (let [res (api/inspect-source
               sample-cli
               {:preview? true
                :output_scope {:kind :columns
                               :delimiter :whitespace
                               :header_row true
                               :columns ["feature" "stage"]
                               :key_column "feature"
                               :row_key "shell_tool"
                               :join :space}})]
      (is (result/ok? res))
      (let [v (:value res)]
        (is (= :output_scope (:mode v)))
        (is (= "shell_tool stable" (:kernel_text v)))
        (is (= (hash/sha256-string "shell_tool stable") (:quote_sha256 v)))))))

(deftest pin-all-supported-modes-validate-and-roundtrip-fresh-test
  (testing "Markdown AST container pin"
    (let [res (api/pin sample-md
                       {:source_id "src-md"
                        :path "docs/guide.md"
                        :container {:kind :heading_section :heading_path ["Overview"]}
                        :span {:exact "First paragraph" :match_mode :raw_markdown}})]
      (is (result/ok? res))
      (let [{:keys [citation resolved snapshot_sha256]} (:value res)]
        (is (result/ok? (schema/validate :citena/Citation citation)))
        (is (= :fresh (:verified_status resolved)))
        (is (= (hash/sha256-string sample-md) snapshot_sha256))
        (is (= :fresh (:status (drift/evaluate-citation citation nil (fn [_ _ _] sample-md) {:strict? true})))))))

  (testing "Raw HTML html_element + exclude multi-<p> quote pin"
    (let [res (api/pin sample-html
                       {:source_id "src-html"
                        :path "snapshots/page.html"
                        :container {:kind :html_element
                                    :selector "article.entry"
                                    :exclude [".copy-button" ".updated"]
                                    :occurrence 1}
                        :span {:exact "First paragraph of the multi-block quote.\n\nSecond paragraph completes the thought."}})]
      (is (result/ok? res))
      (let [{:keys [citation inspect]} (:value res)]
        (is (result/ok? (schema/validate :citena/Citation citation)))
        (is (= :rendered_text (get-in citation [:span :match_mode])))
        (is (= [{:selector ".copy-button" :matches 1}
                {:selector ".updated" :matches 1}]
               (:exclude_counts inspect)))
        (is (= :fresh (:status (drift/evaluate-citation citation nil (fn [_ _ _] sample-html) {:strict? true})))))))

  (testing "local_cli output_scope pin (without span)"
    (let [res (api/pin sample-cli
                       {:source_id "src-cli"
                        :path "snapshots/features.txt"
                        :output_scope {:kind :columns
                                       :delimiter :whitespace
                                       :header_row true
                                       :columns ["feature" "stage"]
                                       :key_column "feature"
                                       :row_key "hooks_v2"}})]
      (is (result/ok? res))
      (let [{:keys [citation resolved]} (:value res)]
        (is (result/ok? (schema/validate :citena/Citation citation)))
        (is (= "hooks_v2 beta" (:quote resolved)))
        (is (= :fresh (:status (drift/evaluate-citation citation nil (fn [_ _ _] sample-cli) {:strict? true})))))))

  (testing "Whole-file anchor pin"
    (let [toml "[core]\nmode = \"strict\"\n"
          res (api/pin toml
                       {:source_id "src-toml"
                        :path "config.toml"
                        :span {:start "[core]" :end "mode = \"strict\"" :match_mode :raw_markdown}})]
      (is (result/ok? res))
      (let [cit (:citation (:value res))]
        (is (not (contains? (:hashes cit) :container_exact_sha256)))
        (is (result/ok? (schema/validate :citena/Citation cit)))
        (is (= :fresh (:status (drift/evaluate-citation cit nil (fn [_ _ _] toml) {:strict? true})))))))

  (testing "mode: absence pin over exhaustive catalog table"
    (let [res (api/pin sample-md
                       {:source_id "src-catalog"
                        :path "docs/flags.md"
                        :mode :absence
                        :verification_status :unsupported
                        :container {:kind :table :heading_path ["overview" "flags"] :index 0}})]
      (is (result/ok? res))
      (let [cit (:citation (:value res))]
        (is (= :absence (:mode cit)))
        (is (result/ok? (schema/validate :citena/Citation cit)))
        (is (= :fresh (:status (drift/evaluate-citation cit nil (fn [_ _ _] sample-md) {:strict? true})))))))

  (testing "mode: absence with --match-mode only synthesizes whole-container exact span in requested match_mode"
    (let [res (api/pin sample-md
                       {:source_id "src-catalog"
                        :path "docs/flags.md"
                        :mode :absence
                        :verification_status :unsupported
                        :container {:kind :table :heading_path ["overview" "flags"] :index 0}
                        :span {:match_mode :rendered_text}})]
      (is (result/ok? res))
      (let [cit (:citation (:value res))]
        (is (= :absence (:mode cit)))
        (is (= :rendered_text (get-in cit [:span :match_mode])))
        (is (= "Flag | Supported\n--strict | yes\n--format | yes" (get-in cit [:span :exact])))
        (is (result/ok? (schema/validate :citena/Citation cit)))
        (is (= :fresh (:status (drift/evaluate-citation cit nil (fn [_ _ _] sample-md) {:strict? true})))))))

  (testing "string-valued spec inputs decode via citena.schema/decode and preserve exact error codes"
    (let [ok-html (api/pin sample-html
                           {:source_id "src-html"
                            :mode "cite"
                            :container {:kind "html_element"
                                        :selector "article.entry"
                                        :exclude '(".copy-button" ".updated")
                                        :occurrence 1}
                            :span {:exact "First paragraph of the multi-block quote."
                                   :match_mode "rendered_text"
                                   :prefix nil
                                   :suffix nil}})
          ok-cli (api/pin sample-cli
                          {:source_id "src-cli"
                           :output_scope {:kind "columns"
                                          :delimiter "whitespace"
                                          :header_row true
                                          :columns ["feature" "stage"]
                                          :key_column "feature"
                                          :row_key "shell_tool"
                                          :join "space"}})
          bad-mode (api/pin sample-md {:source_id "src-md" :mode "bogus" :span {:exact "First"}})
          bad-mm (api/pin sample-md {:source_id "src-md" :span {:exact "First" :match_mode "bogus"}})]
      (is (result/ok? ok-html))
      (is (= :rendered_text (get-in ok-html [:value :citation :span :match_mode])))
      (is (vector? (get-in ok-html [:value :citation :container :exclude])))
      (is (result/ok? ok-cli))
      (is (= "shell_tool stable" (get-in ok-cli [:value :resolved :quote])))
      (is (result/err? bad-mode))
      (is (= :pin/invalid-mode (-> bad-mode :errors first :code)))
      (is (result/err? bad-mm))
      (is (= :anchor/invalid-match-mode (-> bad-mm :errors first :code))))))

(deftest ambiguity-diagnostics-and-auto-borders-test
  (let [text "prefixA 🚀 target 🚀 suffixA and prefixB 🔥 target 🔥 suffixB"]
    (testing "ambiguous span without occurrence fails closed with exact candidate diagnostics"
      (let [res (api/pin text
                         {:source_id "src-amb"
                          :span {:exact "target" :match_mode :raw_markdown}})]
        (is (result/err? res))
        (let [err (first (:errors res))
              cands (:candidates err)]
          (is (= :anchor/ambiguous-span (:code err)))
          (is (= 2 (count cands)))
          (is (= [1 2] (mapv :occurrence cands)))
          (is (every? #(and (int? (:start %)) (int? (:end %))
                            (string? (:prefix %)) (string? (:suffix %)))
                      cands)))))

    (testing "auto-borders without occurrence fails closed"
      (let [res (api/pin text
                         {:source_id "src-amb"
                          :auto-borders true
                          :span {:exact "target" :match_mode :raw_markdown}})]
        (is (result/err? res))
        (is (= :pin/invalid-auto-borders (-> res :errors first :code)))))

    (testing "occurrence + auto-borders derives minimal surrogate-safe prefix/suffix without occurrence"
      (let [res (api/pin text
                         {:source_id "src-amb"
                          :auto-borders true
                          :span {:exact "target" :occurrence 2 :match_mode :raw_markdown}})]
        (is (result/ok? res))
        (let [cit (:citation (:value res))
              span (:span cit)]
          (is (nil? (:occurrence span)))
          (is (or (some? (:prefix span)) (some? (:suffix span))))
          ;; Verify derived borders never split surrogate pairs
          (doseq [b (remove nil? [(:prefix span) (:suffix span)])]
            (is (not (Character/isHighSurrogate (.charAt ^String b (dec (.length ^String b))))))
            (is (not (Character/isLowSurrogate (.charAt ^String b 0)))))
          (is (= :fresh (:status (drift/evaluate-citation cit nil (fn [_ _ _] text) {:strict? true})))))))

    (testing "fails closed when no unique border can distinguish occurrence within max steps"
      (let [indistinguishable (str (apply str (repeat 20 "a")) "X" (apply str (repeat 20 "a"))
                                   "|"
                                   (apply str (repeat 20 "a")) "X" (apply str (repeat 20 "a")))
            res (pin/derive-auto-borders indistinguishable
                                         {:exact "X" :occurrence 2 :match_mode :raw_markdown}
                                         {:max-auto-border-steps 5})]
        (is (result/err? res))
        (is (= :pin/auto-borders-ambiguous (-> res :errors first :code)))))))

(defspec pinned-citations-roundtrip-yaml-schema-and-fresh-drift 35
  (prop/for-all [title (gen/not-empty gen/string-alphanumeric)
                 p1 (gen/not-empty gen/string-alphanumeric)
                 p2 (gen/not-empty gen/string-alphanumeric)
                 noise (gen/not-empty gen/string-alphanumeric)]
                (let [html-doc (str "<html><body><article id=\"a\"><div class=\"copy\">" noise "</div>"
                                    "<h2>" title "</h2>"
                                    "<p>Lead " p1 " end.</p>"
                                    "<p>Next " p2 " tail.</p>"
                                    "</article></body></html>")
                      quote-str (str "Lead " p1 " end.\n\nNext " p2 " tail.")
                      pin-res (api/pin html-doc
                                       {:source_id "src-prop"
                                        :path "snap.html"
                                        :container {:kind :html_element
                                                    :selector "article#a"
                                                    :exclude [".copy"]}
                                        :span {:exact quote-str}})
                      emitted (when (result/ok? pin-res)
                                (yaml/emit-string (:citation (:value pin-res))))
                      reparsed (when (and emitted (result/ok? emitted))
                                 (yaml/parse-string (:value emitted)))
                      decoded (when (and reparsed (result/ok? reparsed))
                                (schema/decode :citena/Citation (:value reparsed)))
                      validated (when decoded (schema/validate :citena/Citation decoded))
                      evaled (when (and validated (result/ok? validated))
                               (drift/evaluate-citation (:value validated)
                                                        nil
                                                        (fn [_ _ _] html-doc)
                                                        {:strict? true}))]
                  (and (result/ok? pin-res)
                       (result/ok? emitted)
                       (result/ok? reparsed)
                       (result/ok? validated)
                       (= (:citation (:value pin-res)) (:value validated))
                       (= :fresh (:status evaled))
                       (= :unchanged (:reason evaled))))))
