(ns citena.hash-test
  (:require
   [citena.hash :as hash]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]))

(deftest sha256-format-and-known-vector-test
  (is (= "sha256:e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
         (hash/sha256-string "")))
  (is (= "sha256:2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"
         (hash/sha256-bytes (.getBytes "hello" "UTF-8")))))

(deftest prose-vs-line-sensitive-normalization-test
  (testing "prose containers collapse soft breaks and inline spaces while keeping paragraph breaks"
    (let [wrapped-80 "One two three four\nfive six seven.\r\n  \r\nSecond\t\tpara\ncontinues here.  "
          wrapped-100 "One two three four five six seven.\n\nSecond para continues here."]
      (doseq [kind hash/prose-container-kinds]
        (is (= "One two three four five six seven.\n\nSecond para continues here."
               (hash/normalize-whitespace kind wrapped-80))
            (str kind))
        (is (= (hash/container-norm-sha256 kind wrapped-80)
               (hash/container-norm-sha256 kind wrapped-100))
            (str kind)))))

  (testing "fenced_code and table preserve newlines and indentation"
    (let [code-a "```python\r\nif True:   \r\n    x = 1\r\n```"
          code-b "```python\nif True:\n    x = 1\n```"
          code-bad-indent "```python\nif True:\n  x = 1\n```"
          code-joined "```python\nif True: x = 1\n```"
          table-a "| a | b |  \r\n| - | - |\r\n| 1 | 2 |"
          table-b "| a | b |\n| - | - |\n| 1 | 2 |"
          table-joined "| a | b | | - | - | | 1 | 2 |"]
      (is (= (hash/container-norm-sha256 :fenced_code code-a)
             (hash/container-norm-sha256 :fenced_code code-b)))
      (is (not= (hash/container-norm-sha256 :fenced_code code-b)
                (hash/container-norm-sha256 :fenced_code code-bad-indent)))
      (is (not= (hash/container-norm-sha256 :fenced_code code-b)
                (hash/container-norm-sha256 :fenced_code code-joined)))
      (is (= (hash/container-norm-sha256 :table table-a)
             (hash/container-norm-sha256 :table table-b)))
      (is (not= (hash/container-norm-sha256 :table table-b)
                (hash/container-norm-sha256 :table table-joined)))))

  (testing "rejects unknown container kind"
    (is (thrown? clojure.lang.ExceptionInfo
                 (hash/normalize-whitespace :line_range "x")))))

(deftest rfc-8785-jcs-canonical-json-vectors-test
  (testing "sorts object keys by UTF-16 code units and normalizes numbers/Unicode"
    (is (= "{\"a\":1,\"b\":[true,false,null]}"
           (hash/canonical-json {"b" [true false nil] "a" 1})))
    (is (= "{\"numbers\":[333333333.3333333,1e+30,4.5,0.002,1e-27]}"
           (hash/canonical-json {"numbers" [333333333.33333329 1E30 4.50 2e-3 0.000000000000000000000000001]})))
    (is (= "{\"\\r\":\"Carriage Return\",\"\u0080\":\"Control\",\"€\":\"Euro Sign\"}"
           (hash/canonical-json {"\r" "Carriage Return"
                                 "€" "Euro Sign"
                                 "\u0080" "Control"})))
    (is (= (hash/sha256-canonical-json {:z 1 :a {:d 4 :c 3}})
           (hash/sha256-canonical-json {"a" {"c" 3 "d" 4} "z" 1})))))

(defspec sha256-always-produces-prefixed-lowercase-hex 40
  (prop/for-all [s gen/string]
                (boolean (re-matches #"^sha256:[0-9a-f]{64}$" (hash/sha256-string s)))))

(defspec prose-rewrap-leaves-container-norm-hash-invariant 40
  (prop/for-all [words-and-seps
                 (gen/bind (gen/vector (gen/elements ["alpha" "beta" "gamma" "delta" "日本語"]) 2 10)
                           (fn [words]
                             (gen/tuple (gen/return words)
                                        (gen/vector (gen/elements [" " "  " "\t" "\n" "\r\n"])
                                                    (dec (count words))))))]
                (let [[words seps] words-and-seps
                      joined (str (apply str (interleave words seps)) (last words))
                      flat (string/join " " words)]
                  (= (hash/container-norm-sha256 :paragraph flat)
                     (hash/container-norm-sha256 :paragraph joined)))))
