(ns citena.markdown-test
  (:require
   [citena.markdown :as markdown]
   [citena.markdown.commonmark :as commonmark]
   [citena.result :as result]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop])
  (:import
   (java.nio.charset StandardCharsets)))

(def ^:private adapter (commonmark/parser))

(defn- by-kind
  [containers kind]
  (filterv #(= kind (:kind %)) containers))

(deftest multibyte-utf8-emoji-smart-quotes-cjk-test
  (let [doc (str "# 🚀 “Intro” — 日本語\n\n"
                 "Emoji 😀 and smart quotes “hello” plus CJK 中文.\n\n"
                 "Second paragraph after multibyte text.\n")
        raw (.getBytes doc StandardCharsets/UTF_8)
        containers-res (commonmark/parse-containers adapter raw)
        headings-res (commonmark/extract-headings adapter raw)]
    (is (result/ok? containers-res))
    (is (result/ok? headings-res))
    (let [containers (:value containers-res)
          headings (:value headings-res)
          paras (by-kind containers :paragraph)]
      (is (= 1 (count headings)))
      (is (= "🚀 “Intro” — 日本語" (:text (first headings))))
      (is (= :atx (:style (first headings))))
      (is (= 1 (:level (first headings))))
      (is (= "Emoji 😀 and smart quotes “hello” plus CJK 中文." (:text (first paras))))
      (is (= "Second paragraph after multibyte text." (:text (second paras))))
      (doseq [c containers]
        (let [expected-bytes (markdown/slice-bytes raw (:byte-start c) (:byte-end c))]
          (is (= (String. expected-bytes StandardCharsets/UTF_8) (:text c))))))))

(deftest duplicate-heading-slugs-and-collision-test
  (let [doc (str "# Overview\n\nFirst.\n\n"
                 "# Overview\n\nSecond.\n\n"
                 "# Overview-1\n\nLiteral suffix.\n\n"
                 "# Overview\n\nThird.\n")
        headings-res (commonmark/extract-headings adapter doc)]
    (is (result/ok? headings-res))
    (is (= ["overview" "overview-1" "overview-1-1" "overview-2"]
           (mapv :slug (:value headings-res))))
    (is (= ["overview" "overview" "overview-1" "overview"]
           (mapv :base-slug (:value headings-res))))))

(deftest heading-slug-inline-code-links-and-nfkc-test
  (is (= "café-foo-bar"
         (markdown/slugify-heading "Cafe\u0301 `foo` & BAR!!")))
  (is (= "section"
         (markdown/slugify-heading "??? --- !!!")))
  (let [doc "## Using `citena` and [CommonMark](https://example.org)\n\nBody.\n"
        headings (:value (commonmark/extract-headings adapter doc))]
    (is (= "Using citena and CommonMark" (:text (first headings))))
    (is (= "using-citena-and-commonmark" (:slug (first headings))))))

(deftest setext-and-atx-heading-metadata-test
  (let [doc (str "Main Title\n"
                 "==========\n\n"
                 "Sub Title\n"
                 "---------\n\n"
                 "### Third Level\n\n"
                 "Paragraph.\n")
        raw (.getBytes doc StandardCharsets/UTF_8)
        headings (:value (commonmark/extract-headings adapter raw))]
    (is (= 3 (count headings)))
    (is (= [{:level 1 :style :setext :text "Main Title"}
            {:level 2 :style :setext :text "Sub Title"}
            {:level 3 :style :atx :text "Third Level"}]
           (mapv #(select-keys % [:level :style :text]) headings)))
    (is (= "Main Title\n=========="
           (String. (markdown/slice-bytes raw (:byte-start (nth headings 0)) (:byte-end (nth headings 0)))
                    StandardCharsets/UTF_8)))
    (is (= "Sub Title\n---------"
           (String. (markdown/slice-bytes raw (:byte-start (nth headings 1)) (:byte-end (nth headings 1)))
                    StandardCharsets/UTF_8)))))

(deftest blockquotes-multiline-lazy-and-nested-heading-test
  (let [doc (str "# Top\n\n"
                 "> # Quoted heading\n"
                 "> first quoted line\n"
                 "> second quoted line\n"
                 "lazy continuation line\n\n"
                 "Still inside Top section.\n")
        containers (:value (commonmark/parse-containers adapter doc))
        headings (:value (commonmark/extract-headings adapter doc))
        sections (by-kind containers :heading_section)
        bqs (by-kind containers :blockquote)
        paras (by-kind containers :paragraph)]
    (testing "ignores headings inside blockquotes for top-level section boundaries"
      (is (= 1 (count headings)))
      (is (= 1 (count sections)))
      (is (string/includes? (:text (first sections)) "Still inside Top section.")))
    (testing "reconstructs inner paragraph with symmetric prefix stripping across all lines"
      (is (= 1 (count bqs)))
      (is (= (str "> # Quoted heading\n"
                  "> first quoted line\n"
                  "> second quoted line\n"
                  "lazy continuation line")
             (:text (first bqs))))
      (is (= "first quoted line\nsecond quoted line\nlazy continuation line"
             (:text (first paras))))
      (is (true? (:nested? (first paras))))
      (is (= "Still inside Top section." (:text (second paras))))
      (is (false? (:nested? (second paras)))))))

(deftest nested-list-items-prefix-stripping-test
  (let [doc (str "# Lists\n\n"
                 "- outer first\n"
                 "  outer cont\n"
                 "  - inner first\n"
                 "    inner cont\n"
                 "- second outer\n")
        containers (:value (commonmark/parse-containers adapter doc))
        items (by-kind containers :list_item)
        paras (by-kind containers :paragraph)]
    (is (= 3 (count items)))
    (is (= (str "- outer first\n"
                "  outer cont\n"
                "  - inner first\n"
                "    inner cont")
           (:text (first items))))
    (is (= "- inner first\n  inner cont" (:text (second items))))
    (is (= "outer first\nouter cont" (:text (first paras))))
    (is (= "inner first\ninner cont" (:text (second paras))))
    (is (= "second outer" (:text (nth paras 2))))))

(deftest tab-indented-blockquote-and-list-prefix-stripping-test
  (testing "blockquote tab stops respect column of `>`"
    (doseq [[line expected] [[">\tfoo" "  foo"]
                             [" >\tfoo" " foo"]
                             ["  >\tfoo" "foo"]
                             ["   >\tfoo" "   foo"]]]
      (let [containers (:value (commonmark/parse-containers adapter (str line "\n")))
            para (first (by-kind containers :paragraph))]
        (is (= expected (:text para)) (pr-str line)))))

  (testing "ordered and bullet list markers followed by tabs respect marker column"
    (let [ordered (:value (commonmark/parse-containers adapter "1.\tfoo\n    bar\n"))
          bullet (:value (commonmark/parse-containers adapter "-\tfoo\n    bar\n"))]
      (is (= "foo\nbar" (:text (first (by-kind ordered :paragraph)))))
      (is (= "foo\nbar" (:text (first (by-kind bullet :paragraph))))))))

(deftest fenced-code-with-hash-lines-and-gfm-table-test
  (let [doc (str "# Code\n\n"
                 "```bash\n"
                 "# not a heading\n"
                 "echo hi\n"
                 "```\n\n"
                 "| col1 | col2 |\n"
                 "| ---- | ---- |\n"
                 "| a    | b    |\n\n\n"
                 "# Next\n\n"
                 "After.\n")
        containers (:value (commonmark/parse-containers adapter doc))
        headings (:value (commonmark/extract-headings adapter doc))
        sections (by-kind containers :heading_section)
        codes (by-kind containers :fenced_code)
        tables (by-kind containers :table)]
    (is (= ["code" "next"] (mapv :slug headings)))
    (is (= 1 (count codes)))
    (is (= "bash" (:lang (first codes))))
    (is (= "```bash\n# not a heading\necho hi\n```" (:text (first codes))))
    (is (= 1 (count tables)))
    (is (= "| col1 | col2 |\n| ---- | ---- |\n| a    | b    |" (:text (first tables))))
    (testing "heading_section trims trailing blank separator lines before next heading"
      (is (not (string/ends-with? (:text (first sections)) "\n")))
      (is (string/ends-with? (:text (first sections)) "| a    | b    |")))))

(deftest trailing-blank-lines-and-crlf-invariance-test
  (let [doc-a "# Section\n\nBody text.\n\n# Next\n\nTail."
        doc-b "# Section\n\nBody text.\n\n\n   \n# Next\n\nTail.\n\n"
        doc-crlf "# Section\r\n\r\nBody text.\r\n\r\n# Next\r\n\r\nTail.\r\n"
        sec-a (first (by-kind (:value (commonmark/parse-containers adapter doc-a)) :heading_section))
        sec-b (first (by-kind (:value (commonmark/parse-containers adapter doc-b)) :heading_section))
        sec-crlf (first (by-kind (:value (commonmark/parse-containers adapter doc-crlf)) :heading_section))]
    (is (= "# Section\n\nBody text." (:text sec-a)))
    (is (= (:text sec-a) (:text sec-b)))
    (is (= "# Section\r\n\r\nBody text." (:text sec-crlf)))))

(deftest normative-plain-text-walker-test
  (let [doc (str "Intro *em* **strong** ~~gone~~ `code` [link](https://example.org) "
                 "![alt](img.png) &amp; line1\n"
                 "line2  \n"
                 "line3\n\n"
                 "<span>raw</span>kept\n\n"
                 "| h1 | h2 |\n"
                 "| -- | -- |\n"
                 "| v1 | v2 |\n")
        plain-res (commonmark/render-plain-text adapter doc)]
    (is (result/ok? plain-res))
    (is (= (str "Intro em strong gone code link alt & line1 line2\nline3\n\n"
                "rawkept\n\n"
                "h1 | h2\nv1 | v2")
           (:value plain-res)))))

(deftest invalid-utf8-returns-structured-error-test
  (let [bad-bytes (byte-array [(unchecked-byte 0xFF) (unchecked-byte 0xFE)])
        res (commonmark/parse-containers adapter bad-bytes)]
    (is (result/err? res))
    (is (= :markdown/invalid-utf8 (-> res :errors first :code)))))

(deftest ast-node-limit-enforced-test
  (let [tiny (commonmark/parser {:max-ast-nodes 2})
        res (commonmark/parse-containers tiny "# Title\n\nParagraph.\n")]
    (is (result/err? res))
    (is (= :markdown/ast-too-large (-> res :errors first :code)))))

(defspec top-level-container-slices-match-raw-utf8-bytes 40
  (prop/for-all [title (gen/elements ["Alpha" "🚀 Beta" "日本語" "“Quoted”"])
                 body (gen/elements ["Hello 😀 world." "Smart “quotes” here." "CJK 中文 text."])
                 extra-blanks (gen/choose 1 5)]
                (let [doc (str "# " title "\n\n" body (apply str (repeat extra-blanks "\n")) "# End\n\nBye.\n")
                      raw (.getBytes doc StandardCharsets/UTF_8)
                      containers (:value (commonmark/parse-containers adapter raw))
                      top-level (remove :nested? containers)]
                  (every? (fn [c]
                            (let [sliced (markdown/slice-bytes raw (:byte-start c) (:byte-end c))]
                              (and (= (String. sliced StandardCharsets/UTF_8) (:text c))
                                   (not (string/ends-with? (:text c) "\n"))
                                   (not (string/ends-with? (:text c) "\r")))))
                          top-level))))

(defspec heading-slug-is-idempotent-and-ascii-hyphen-safe 50
  (prop/for-all [s (gen/not-empty gen/string)]
                (let [once (markdown/slugify-heading s)
                      twice (markdown/slugify-heading once)]
                  (and (not (empty? once))
                       (= once twice)
                       (not (string/starts-with? once "-"))
                       (not (string/ends-with? once "-"))))))

(deftest replace-byte-ranges-rejects-invalid-or-overlapping-edits-test
  (let [raw (.getBytes "0123456789" StandardCharsets/UTF_8)]
    (testing "throws on overlapping, inverted, negative, and out-of-bounds edits"
      (doseq [edits [[{:byte-start 0 :byte-end 6 :replacement "A"}
                      {:byte-start 4 :byte-end 8 :replacement "B"}]
                     [{:byte-start 5 :byte-end 3 :replacement "X"}]
                     [{:byte-start -1 :byte-end 2 :replacement "X"}]
                     [{:byte-start 2 :byte-end 11 :replacement "X"}]]]
        (is (thrown? clojure.lang.ExceptionInfo
                     (markdown/replace-byte-ranges raw edits))
            (pr-str edits))))

    (testing "applies contiguous non-overlapping edits cleanly"
      (let [out (markdown/replace-byte-ranges raw [{:byte-start 2 :byte-end 5 :replacement "abc"}
                                                   {:byte-start 5 :byte-end 8 :replacement ""}])]
        (is (= "01abc89" (String. out StandardCharsets/UTF_8)))))))
