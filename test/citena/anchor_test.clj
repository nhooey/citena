(ns citena.anchor-test
  (:require
   [cheshire.core :as json]
   [citena.anchor :as anchor]
   [citena.cli-scope :as cli-scope]
   [citena.hash :as hash]
   [citena.json-parser :as json-parser]
   [citena.markdown.commonmark :as commonmark]
   [citena.result :as result]
   [citena.schema :as schema]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]))

(def ^:private sample-doc
  (str "# Guide\n\n"
       "Use **strict** checks for every *quote* and repeat target twice: target and target.\n\n"
       "```clojure\n"
       "(defn greet [] \"hi\")\n"
       "```\n"))

(deftest three-level-structural-anchor-test
  (let [res (anchor/resolve-anchor
             sample-doc
             {:container {:kind :heading_section
                          :heading_path ["Guide"]}
              :span {:exact "Use **strict** checks"
                     :match_mode :raw_markdown}})]
    (is (result/ok? res))
    (let [{:keys [quote hashes]} (:value res)]
      (is (= "Use **strict** checks" quote))
      (is (= (hash/sha256-string sample-doc) (:file_sha256 hashes)))
      (is (= (hash/sha256-string quote) (:quote_sha256 hashes)))
      (is (contains? hashes :container_exact_sha256))
      (is (contains? hashes :container_norm_sha256))
      (is (result/ok? (schema/validate :citena/AnchorHashes hashes))))))

(deftest whole-file-anchor-omits-container-hashes-test
  (let [toml "[section]\nkey = \"value\"\nflag = true\n"
        res (anchor/resolve-anchor
             toml
             {:span {:startSelector {:exact "[section]"}
                     :endSelector {:exact "flag = true"}
                     :match_mode :raw_markdown}})]
    (is (result/ok? res))
    (let [{:keys [quote hashes container]} (:value res)]
      (is (nil? container))
      (is (= "[section]\nkey = \"value\"\nflag = true" quote))
      (is (not (contains? hashes :container_exact_sha256)))
      (is (not (contains? hashes :container_norm_sha256)))
      (is (= (hash/sha256-string toml) (:file_sha256 hashes)))
      (is (result/ok? (schema/validate :citena/Anchor
                                       {:source_id "src-toml"
                                        :span {:startSelector {:exact "[section]"}
                                               :endSelector {:exact "flag = true"}
                                               :match_mode :raw_markdown}
                                        :hashes hashes}))))))

(deftest raw-markdown-vs-rendered-text-match-mode-test
  (let [raw-res (anchor/resolve-anchor
                 sample-doc
                 {:container {:kind :paragraph :heading_path ["guide"] :index 0}
                  :span {:exact "**strict** checks for every *quote*"
                         :match_mode :raw_markdown}})
        rendered-res (anchor/resolve-anchor
                      sample-doc
                      {:container {:kind :paragraph :heading_path ["guide"] :index 0}
                       :span {:exact "strict checks for every quote"
                              :match_mode :rendered_text}})
        wrong-mode (anchor/resolve-anchor
                    sample-doc
                    {:container {:kind :paragraph :heading_path ["guide"] :index 0}
                     :span {:exact "strict checks for every quote"
                            :match_mode :raw_markdown}})]
    (is (result/ok? raw-res))
    (is (result/ok? rendered-res))
    (is (= "strict checks for every quote" (:quote (:value rendered-res))))
    (is (result/err? wrong-mode))
    (is (= :anchor/missing-span (-> wrong-mode :errors first :code)))))

(deftest ambiguous-border-and-occurrence-disambiguation-test
  (testing "rejects unindexed duplicate span without tighter borders"
    (let [res (anchor/resolve-anchor
               sample-doc
               {:container {:kind :paragraph :heading_path ["guide"] :index 0}
                :span {:exact "target"
                       :match_mode :raw_markdown}})]
      (is (result/err? res))
      (is (= :anchor/ambiguous-span (-> res :errors first :code)))))

  (testing "disambiguates with 1-based occurrence"
    (let [res (anchor/resolve-anchor
               sample-doc
               {:container {:kind :paragraph :heading_path ["guide"] :index 0}
                :span {:exact "target"
                       :occurrence 2
                       :match_mode :raw_markdown}})]
      (is (result/ok? res))
      (is (= 2 (:occurrence (:value res))))))

  (testing "disambiguates with prefix/suffix borders"
    (let [res (anchor/resolve-anchor
               sample-doc
               {:container {:kind :paragraph :heading_path ["guide"] :index 0}
                :span {:exact "target"
                       :prefix "and "
                       :suffix "."
                       :match_mode :raw_markdown}})]
      (is (result/ok? res))
      (is (= "target" (:quote (:value res))))))

  (testing "reports border-mismatch when exact exists without matching borders"
    (let [res (anchor/resolve-anchor
               sample-doc
               {:container {:kind :paragraph :heading_path ["guide"] :index 0}
                :span {:exact "target"
                       :prefix "nope "
                       :match_mode :raw_markdown}})]
      (is (result/err? res))
      (is (= :anchor/border-mismatch (-> res :errors first :code))))))

(deftest rejects-line-range-and-unsupported-containers-test
  (let [line-range-res (anchor/resolve-anchor
                        sample-doc
                        {:container {:kind :line_range :start 1 :end 2}
                         :span {:exact "Guide" :match_mode :raw_markdown}})
        unknown-res (anchor/resolve-anchor
                     sample-doc
                     {:container {:kind :unknown_container
                                  :selector "greet"}
                      :span {:exact "greet" :match_mode :raw_markdown}})]
    (is (= :anchor/unsupported-container (-> line-range-res :errors first :code)))
    (is (= :anchor/unsupported-container (-> unknown-res :errors first :code)))))

(deftest duplicate-heading-and-fenced-code-lang-selection-test
  (let [doc "# Sec\n\nOne.\n\n# Sec\n\nTwo.\n\n```python\nprint(1)\n```\n\n```clojure\n(+ 1 2)\n```\n"
        by-slug (anchor/resolve-anchor doc {:container {:kind :heading_section :heading_path ["sec-1"]}
                                            :span {:exact "Two." :match_mode :raw_markdown}})
        by-occ (anchor/resolve-anchor doc {:container {:kind :heading_section :heading_path ["Sec"] :occurrence 2}
                                           :span {:exact "Two." :match_mode :raw_markdown}})
        by-lang (anchor/resolve-anchor doc {:container {:kind :fenced_code :heading_path ["sec-1"] :lang "clojure" :index 1}
                                            :span {:exact "(+ 1 2)" :match_mode :raw_markdown}})
        doc-wide-by-lang (anchor/resolve-anchor doc {:container {:kind :fenced_code :lang "clojure" :index 0}
                                                     :span {:exact "(+ 1 2)" :match_mode :raw_markdown}})]
    (is (result/ok? by-slug))
    (is (result/ok? by-occ))
    (is (= (:hashes (:value by-slug)) (:hashes (:value by-occ))))
    (is (result/ok? by-lang))
    (is (= "(+ 1 2)" (:quote (:value by-lang))))
    (is (result/ok? doc-wide-by-lang))
    (is (= "(+ 1 2)" (:quote (:value doc-wide-by-lang))))))

(deftest emitted-container-addresses-round-trip-test
  (let [doc (str "Preamble paragraph.\n\n"
                 "```py\nprint(1)\n```\n\n"
                 "```clj\n(+ 1 2)\n```\n\n"
                 "# Sec\n\n"
                 "> Quoted line.\n\n"
                 "- Item one\n\n"
                 "```python\nprint(2)\n```\n\n"
                 "```clojure\n(* 2 3)\n```\n\n"
                 "| a | b |\n| - | - |\n| 1 | 2 |\n")
        containers (:value (commonmark/parse-containers (commonmark/parser) doc))]
    (is (seq containers))
    (doseq [c containers]
      (let [res (anchor/resolve-anchor doc {:container (:address c)
                                            :span {:exact (:text c)
                                                   :match_mode :raw_markdown}})]
        (is (result/ok? res) (pr-str (:address c)))
        (is (= (:address c) (get-in (:value res) [:container :address])))
        (is (= (:text c) (:quote (:value res))))))))

(defspec repeated-token-requires-occurrence-and-resolves-every-index 30
  (prop/for-all [n (gen/choose 2 6)]
                (let [body (apply str (interpose " " (repeat n "tok")))
                      doc (str "# H\n\n" body "\n")
                      amb (anchor/resolve-anchor doc {:container {:kind :paragraph :heading_path ["h"] :index 0}
                                                      :span {:exact "tok" :match_mode :raw_markdown}})
                      all-ok? (every? (fn [k]
                                        (result/ok?
                                         (anchor/resolve-anchor
                                          doc
                                          {:container {:kind :paragraph :heading_path ["h"] :index 0}
                                           :span {:exact "tok" :occurrence k :match_mode :raw_markdown}})))
                                      (range 1 (inc n)))]
                  (and (= :anchor/ambiguous-span (-> amb :errors first :code))
                       all-ok?))))

(deftest cli-output-scope-columns-test
  (let [features-a (str "feature      stage   enabled\r\n"
                        "shell_tool   beta    false\r\n"
                        "hooks_v2     stable  true\r\n\r\n")
        features-b (str "feature      stage   enabled\n"
                        "shell_tool   beta    true\n"
                        "hooks_v2     stable  false\n")
        csv-table "name,tier,local_flag\nalpha,stable,on\nbeta,experimental,off\n"]
    (testing "projects whitespace-delimited columns by header name and ignores unselected columns and CRLF"
      (let [scope {:kind :columns
                   :delimiter :whitespace
                   :header_row true
                   :columns ["feature" "stage"]
                   :join :space}
            res-a (anchor/resolve-anchor features-a {:output_scope scope})
            res-b (anchor/resolve-anchor features-b {:output_scope scope})]
        (is (result/ok? res-a))
        (is (result/ok? res-b))
        (is (= "shell_tool beta\nhooks_v2 stable" (:quote (:value res-a))))
        (is (= (get-in res-a [:value :hashes :quote_sha256])
               (get-in res-b [:value :hashes :quote_sha256])))
        (is (not= (get-in res-a [:value :hashes :file_sha256])
                  (get-in res-b [:value :hashes :file_sha256])))))

    (testing "filters by literal row_key and emits tab-joined selected columns in declared order"
      (let [scope {:kind :columns
                   :delimiter ","
                   :header_row 1
                   :columns ["tier" "name"]
                   :key_column "name"
                   :row_key "beta"
                   :join :tab}
            res (anchor/resolve-anchor csv-table {:output_scope scope})]
        (is (result/ok? res))
        (is (= "experimental\tbeta" (:quote (:value res))))))

    (testing "projects by 1-based column indices with optional span inside scoped text"
      (let [raw "shell_tool   beta   true\nhooks_v2   stable   false\n"
            scope {:kind :columns :delimiter :whitespace :columns [1 2]}
            res (anchor/resolve-anchor raw {:output_scope scope
                                            :span {:exact "shell_tool beta"
                                                   :match_mode :raw_markdown}})]
        (is (result/ok? res))
        (is (= "shell_tool beta" (:quote (:value res))))
        (is (= "shell_tool beta\nhooks_v2 stable" (:scoped_text (:value res))))))

    (testing "fails closed on out-of-range column, missing header, duplicate header, and missing row_key"
      (is (= :scope/column-out-of-range
             (-> (cli-scope/project-bytes "a b\n" {:kind :columns :delimiter :whitespace :columns [1 5]})
                 :errors first :code)))
      (is (= :scope/missing-header-row
             (-> (cli-scope/project-bytes "a b\n" {:kind :columns :delimiter :whitespace :columns ["a"]})
                 :errors first :code)))
      (is (= :scope/missing-header-column
             (-> (cli-scope/project-bytes "a b\n1 2\n" {:kind :columns :delimiter :whitespace :header_row true :columns ["missing"]})
                 :errors first :code)))
      (is (= :scope/duplicate-header-column
             (-> (cli-scope/project-bytes "a a\n1 2\n" {:kind :columns :delimiter :whitespace :header_row true :columns ["a"]})
                 :errors first :code)))
      (is (= :scope/row-not-found
             (-> (cli-scope/project-bytes "a b\n1 2\n" {:kind :columns :delimiter :whitespace :columns [1] :key_column 1 :row_key "nope"})
                 :errors first :code))))))

(deftest json-pointer-container-and-border-section-test
  (testing "RFC 6901 ~0/~1 unescaping, array indexing, scalars, and RFC 8785 JCS canonicalization via json_pointer container"
    (let [json-a "{\"a/b\":{\"c~d\":[{\"z\":2,\"a\":1}],\"~1\":\"tilde-one\",\"flag\":true,\"empty\":null,\"num\":42.0},\"noisy\":\"123\"}"
          json-b "{\"noisy\":\"999\",\"a/b\":{\"num\":42,\"empty\":null,\"flag\":true,\"~1\":\"tilde-one\",\"c~d\":[{\"a\":1,\"z\":2}]}}"
          cont-obj {:kind :json_pointer :pointer "/a~1b/c~0d/0"}
          cont-tilde {:kind :json_pointer :pointer "/a~1b/~01"}
          cont-null {:kind :json_pointer :pointer "/a~1b/empty"}
          cont-num {:kind :json_pointer :pointer "/a~1b/num"}
          cont-bool {:kind :json_pointer :pointer "/a~1b/flag"}
          res-a (anchor/resolve-anchor json-a {:container cont-obj :span {:exact "{\"a\":1,\"z\":2}" :match_mode :raw_markdown}})
          res-b (anchor/resolve-anchor json-b {:container cont-obj :span {:exact "{\"a\":1,\"z\":2}" :match_mode :raw_markdown}})
          res-tilde (json-parser/project-json-pointer json-a cont-tilde)
          res-null (json-parser/project-json-pointer json-a cont-null)
          res-num (json-parser/project-json-pointer json-a cont-num)
          res-bool (json-parser/project-json-pointer json-a cont-bool)]
      (is (result/ok? res-a))
      (is (result/ok? res-b))
      (is (= "{\"a\":1,\"z\":2}" (:quote (:value res-a))))
      (is (= (get-in res-a [:value :hashes :container_exact_sha256])
             (get-in res-b [:value :hashes :container_exact_sha256])))
      (is (= (get-in res-a [:value :hashes :quote_sha256])
             (get-in res-b [:value :hashes :quote_sha256])))
      (is (result/ok? res-tilde))
      (is (= "\"tilde-one\"" (:value res-tilde)))
      (is (= "null" (:value res-null)))
      (is (= "42" (:value res-num)))
      (is (= "true" (:value res-bool)))))

  (testing "cli-scope rejects json_pointer output_scope (json_pointer lives solely in Container)"
    (is (= :scope/invalid-scope
           (-> (cli-scope/project-bytes "{\"a\":1}" {:kind :json_pointer :pointer "/a"})
               :errors first :code))))

  (testing "json-parser fails closed on empty/blank JSON, trailing garbage, invalid JSON, invalid RFC 6901 pointer, and missing paths"
    (is (= :json/invalid-json
           (-> (json-parser/project-json-pointer "" {:kind :json_pointer :pointer ""})
               :errors first :code)))
    (is (= :json/invalid-json
           (-> (json-parser/project-json-pointer "   \n" {:kind :json_pointer :pointer ""})
               :errors first :code)))
    (is (= :json/invalid-json
           (-> (json-parser/project-json-pointer "{\"a\":1} trailing" {:kind :json_pointer :pointer "/a"})
               :errors first :code)))
    (is (= :json/invalid-json
           (-> (json-parser/project-json-pointer "{\"a\":1} {\"b\":2}" {:kind :json_pointer :pointer "/a"})
               :errors first :code)))
    (is (= :json/invalid-json
           (-> (json-parser/project-json-pointer "{not-json" {:kind :json_pointer :pointer "/a"})
               :errors first :code)))
    (is (= "null"
           (:value (json-parser/project-json-pointer "null\n" {:kind :json_pointer :pointer ""}))))
    (is (= :anchor/invalid-container
           (-> (json-parser/project-json-pointer "{\"a\":1}" {:kind :json_pointer :pointer "a"})
               :errors first :code)))
    (is (= :anchor/invalid-container
           (-> (json-parser/project-json-pointer "{\"a\":1}" {:kind :json_pointer :pointer "/a~2b"})
               :errors first :code)))
    (is (= :anchor/missing-container
           (-> (json-parser/project-json-pointer "{\"a\":[10]}" {:kind :json_pointer :pointer "/a/01"})
               :errors first :code)))
    (is (= :anchor/missing-container
           (-> (json-parser/project-json-pointer "{\"a\":[10]}" {:kind :json_pointer :pointer "/a/5"})
               :errors first :code)))
    (is (= :anchor/missing-container
           (-> (json-parser/project-json-pointer "{\"a\":1}" {:kind :json_pointer :pointer "/missing"})
               :errors first :code))))

  (testing "border_section extracts literal bounded sections with CRLF normalization and occurrence disambiguation"
    (let [help-out (str "Usage: tool\r\n\r\n"
                        "Flags:\r\n  --strict  Strict mode\r\n  --format  Output format\r\nEndFlags\r\n"
                        "Flags:\r\n  --extra   Extra flag\r\nEndFlags\r\n")
          amb-res (cli-scope/project-bytes help-out {:kind :border_section :start "Flags:\n" :end "\nEndFlags"})
          occ-res (anchor/resolve-anchor help-out {:output_scope {:kind :border_section
                                                                  :start "Flags:\n"
                                                                  :end "\nEndFlags"
                                                                  :occurrence 2}})
          miss-res (cli-scope/project-bytes help-out {:kind :border_section :start "Nope" :end "EndFlags"})
          border-err (cli-scope/project-bytes help-out {:kind :border_section
                                                        :start "Flags:\n"
                                                        :end "\nEndFlags"
                                                        :prefix "WRONG:"})]
      (is (= :scope/ambiguous-border (-> amb-res :errors first :code)))
      (is (result/ok? occ-res))
      (is (= "Flags:\n  --extra   Extra flag\nEndFlags" (:quote (:value occ-res))))
      (is (= :scope/missing-border (-> miss-res :errors first :code)))
      (is (= :scope/border-mismatch (-> border-err :errors first :code))))))

(defspec columns-projection-ignores-unselected-column-mutations 40
  (prop/for-all [host-flag-a (gen/elements ["true" "false" "enabled" "disabled"])
                 host-flag-b (gen/elements ["true" "false" "enabled" "disabled"])
                 stage (gen/elements ["alpha" "beta" "stable"])]
                (let [out-a (str "feature stage enabled\nmy_feat " stage " " host-flag-a "\n")
                      out-b (str "feature stage enabled\nmy_feat " stage " " host-flag-b "\n")
                      scope {:kind :columns
                             :delimiter :whitespace
                             :header_row true
                             :columns ["feature" "stage"]}
                      ra (anchor/resolve-anchor out-a {:output_scope scope})
                      rb (anchor/resolve-anchor out-b {:output_scope scope})]
                  (and (result/ok? ra)
                       (result/ok? rb)
                       (= (get-in ra [:value :hashes :quote_sha256])
                          (get-in rb [:value :hashes :quote_sha256]))))))

(defspec json-pointer-jcs-invariant-under-object-key-reordering 40
  (prop/for-all [k1 (gen/not-empty gen/string-alphanumeric)
                 k2 (gen/not-empty gen/string-alphanumeric)
                 v1 gen/small-integer
                 v2 (gen/not-empty gen/string-alphanumeric)
                 noise (gen/not-empty gen/string-alphanumeric)]
                (let [k2' (if (= k1 k2) (str k2 "_2") k2)
                      json-1 (str "{\"target\":{"
                                  (json/generate-string k1) ":" v1 ","
                                  (json/generate-string k2') ":" (json/generate-string v2)
                                  "},\"noise\":" (json/generate-string noise) "}")
                      json-2 (str "{\"noise\":\"other\",\"target\":{"
                                  (json/generate-string k2') ":" (json/generate-string v2) ","
                                  (json/generate-string k1) ":" v1
                                  "}}")
                      cont {:kind :json_pointer :pointer "/target"}
                      r1 (json-parser/extract-container json-1 cont)
                      r2 (json-parser/extract-container json-2 cont)]
                  (and (result/ok? r1)
                       (result/ok? r2)
                       (= (get-in r1 [:value :text])
                          (get-in r2 [:value :text]))
                       (= (hash/sha256-string (get-in r1 [:value :text]))
                          (hash/sha256-string (get-in r2 [:value :text])))))))

(deftest html-element-anchor-and-span-candidates-test
  (let [html-doc (str "<html><body><article id=\"guide\">"
                      "<div class=\"copy-button\">Copy</div>"
                      "<p>Alpha target one.</p>"
                      "<p>Beta target two.</p>"
                      "</article></body></html>")]
    (testing "resolves multi-<p> css quote in rendered_text and rejects raw_markdown"
      (let [ok-res (anchor/resolve-anchor
                    html-doc
                    {:container {:kind :css
                                 :value "article#guide"
                                 :exclude [".copy-button"]}
                     :span {:exact "Alpha target one.\n\nBeta target two."
                            :match_mode :rendered_text}})
            refined-res (anchor/resolve-anchor
                         html-doc
                         {:container {:kind :css
                                      :type "CssSelector"
                                      :value "article#guide"
                                      :exclude [".copy-button"]
                                      :refinedBy {:type "TextQuoteSelector"
                                                  :exact "Alpha target one."
                                                  :match_mode :rendered_text}}})
            bad-mm (anchor/resolve-anchor
                    html-doc
                    {:container {:kind :css
                                 :value "article#guide"}
                     :span {:exact "Alpha"
                            :match_mode :raw_markdown}})]
        (is (result/ok? ok-res))
        (is (result/ok? refined-res))
        (is (= "Alpha target one." (get-in refined-res [:value :quote])))
        (is (= (hash/sha256-string "Alpha target one.\n\nBeta target two.")
               (get-in ok-res [:value :hashes :container_exact_sha256])))
        (is (= (hash/container-norm-sha256 :css "Alpha target one.\n\nBeta target two.")
               (get-in ok-res [:value :hashes :container_norm_sha256])))
        (is (result/err? bad-mm))
        (is (= :anchor/invalid-match-mode (-> bad-mm :errors first :code)))))

    (testing "ambiguous span exposes candidate occurrences, offsets, and surrounding context"
      (let [amb-res (anchor/resolve-anchor
                     html-doc
                     {:container {:kind :css
                                  :value "article#guide"
                                  :exclude [".copy-button"]}
                      :span {:exact "target"
                             :match_mode :rendered_text}})
            err (first (:errors amb-res))
            cands (:candidates err)]
        (is (result/err? amb-res))
        (is (= :anchor/ambiguous-span (:code err)))
        (is (= 2 (count cands)))
        (is (= [1 2] (mapv :occurrence cands)))
        (is (= "Alpha " (:prefix (first cands))))
        (is (= " one.\n\nBeta target two." (:suffix (first cands))))))))

(deftest bounded-inline-ignore-spans-anchor-test
  (testing "css, markdown paragraph, and output_scope scrub bounded inline spans before hashing"
    (let [rules [{:start "(page rendered " :end " UTC)" :max_chars 48}]
          html-v1 "<html><body><article id=\"a\"><p>Limit is 200k (page rendered 2026-12-20 15:04 UTC).</p></article></body></html>"
          html-v2 "<html><body><article id=\"a\"><p>Limit is 200k (page rendered 2026-12-21 09:00 UTC).</p></article></body></html>"
          html-prose "<html><body><article id=\"a\"><p>Limit is 200k! (page rendered 2026-12-21 09:00 UTC).</p></article></body></html>"
          spec {:container {:kind :css :value "article#a"}
                :span {:exact "Limit is 200k" :match_mode :rendered_text}}
          r1 (anchor/resolve-anchor html-v1 spec {:ignore-spans rules})
          r2 (anchor/resolve-anchor html-v2 spec {:ignore-spans rules})
          r-prose (anchor/resolve-anchor html-prose spec {:ignore-spans rules})
          md-v1 "# Spec\n\nLimit is 200k (page rendered 2026-12-20 15:04 UTC).\n"
          md-v2 "# Spec\n\nLimit is 200k (page rendered 2026-12-21 09:00 UTC).\n"
          md-spec {:container {:kind :paragraph :heading_path ["Spec"] :index 0}
                   :span {:exact "Limit is 200k" :match_mode :raw_markdown}}
          m1 (anchor/resolve-anchor md-v1 md-spec {:ignore-spans rules})
          m2 (anchor/resolve-anchor md-v2 md-spec {:ignore-spans rules})
          cli-v1 "Flags:\n  --strict (page rendered 2026-12-20 15:04 UTC)\nEndFlags\n"
          cli-v2 "Flags:\n  --strict (page rendered 2026-12-21 09:00 UTC)\nEndFlags\n"
          cli-spec {:output_scope {:kind :border_section :start "Flags:\n" :end "\nEndFlags"}}
          c1 (anchor/resolve-anchor cli-v1 cli-spec {:ignore-spans rules})
          c2 (anchor/resolve-anchor cli-v2 cli-spec {:ignore-spans rules})
          empty-html "<html><body><article id=\"a\"><p>(page rendered 2026-12-20 15:04 UTC)</p></article></body></html>"
          r-empty (anchor/resolve-anchor empty-html spec {:ignore-spans rules})]
      (is (result/ok? r1))
      (is (result/ok? r2))
      (is (= "Limit is 200k [citena:volatile]." (get-in r1 [:value :target_text])))
      (is (= (get-in r1 [:value :hashes :container_exact_sha256])
             (get-in r2 [:value :hashes :container_exact_sha256])))
      (is (= (get-in r1 [:value :hashes :container_norm_sha256])
             (get-in r2 [:value :hashes :container_norm_sha256])))
      (is (= (get-in r1 [:value :hashes :quote_sha256])
             (get-in r2 [:value :hashes :quote_sha256])))
      (is (not= (get-in r1 [:value :hashes :container_exact_sha256])
                (get-in r-prose [:value :hashes :container_exact_sha256])))
      (is (= [{:start "(page rendered " :end " UTC)" :max_chars 48 :matches 1}]
             (get-in r1 [:value :ignore_span_counts])))
      (is (result/ok? m1))
      (is (result/ok? m2))
      (is (= (get-in m1 [:value :hashes :container_exact_sha256])
             (get-in m2 [:value :hashes :container_exact_sha256])))
      (is (result/ok? c1))
      (is (result/ok? c2))
      (is (= (get-in c1 [:value :hashes :quote_sha256])
             (get-in c2 [:value :hashes :quote_sha256])))
      (is (= :anchor/invalid-container (-> r-empty :errors first :code))))))

(deftest w3c-range-selector-disambiguation-and-legacy-rejection-test
  (let [doc "First [start] alpha [end]. Second [start] beta [end]."]
    (testing "resolves RangeSelector with per-bound prefix/suffix disambiguation"
      (let [res (anchor/resolve-anchor
                 doc
                 {:span {:type "RangeSelector"
                         :startSelector {:type "TextQuoteSelector"
                                         :exact "[start]"
                                         :prefix "Second "}
                         :endSelector {:type "TextQuoteSelector"
                                       :exact "[end]"
                                       :prefix " beta "}
                         :match_mode :raw_markdown}})]
        (is (result/ok? res) (pr-str res))
        (is (= "[start] beta [end]" (get-in res [:value :quote])))))

    (testing "rejects legacy :start/:end BorderSpan fail-closed"
      (let [res (anchor/resolve-anchor
                 doc
                 {:span {:start "[start]" :end "[end]" :match_mode :raw_markdown}})]
        (is (result/err? res))
        (is (= :anchor/invalid-span (-> res :errors first :code)))))))
