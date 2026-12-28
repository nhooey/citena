(ns citena.parser-test
  (:require
   [cheshire.core :as json]
   [citena.api :as api]
   [citena.drift :as drift]
   [citena.hash :as hash]
   [citena.json-parser :as json-parser]
   [citena.parser :as parser]
   [citena.result :as result]
   [citena.schema :as schema]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check :as tc]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop])
  (:import
   (java.nio.charset StandardCharsets)))

(defn- utf8-bytes
  ^bytes [^String s]
  (.getBytes s StandardCharsets/UTF_8))

(deftest default-registry-and-format-dispatch-test
  (let [reg (parser/default-parsers)]
    (is (= #{:markdown :html :json :cli} (set (keys reg))))
    (is (every? #(satisfies? parser/ContentParser %) (vals reg)))

    (testing "lookup by format keyword or container selector"
      (is (result/ok? (parser/lookup-parser reg :markdown)))
      (is (result/ok? (parser/lookup-parser reg {:kind :heading_section :heading_path ["Intro"]})))
      (is (result/ok? (parser/lookup-parser reg {:kind :html_element :selector "article"})))
      (is (result/ok? (parser/lookup-parser reg {:kind :json_pointer :pointer "/a"})))
      (is (result/ok? (parser/lookup-parser reg {:kind :columns :delimiter :whitespace :columns [1]}))))

    (testing "fail closed on unknown format or invalid parser"
      (let [missing (parser/lookup-parser reg :unknown_fmt)]
        (is (result/err? missing))
        (is (= :parser/unsupported-format (get-in missing [:errors 0 :code]))))
      (let [bad-reg (assoc reg :json :not-a-parser)
            bad (parser/lookup-parser bad-reg :json)]
        (is (result/err? bad))
        (is (= :parser/invalid-parser (get-in bad [:errors 0 :code])))))))

(deftest json-parser-rfc6901-and-jcs-test
  (let [reg (parser/default-parsers)
        doc (utf8-bytes "{\"b\":2,\"a/b\":{\"c~d\":\"hello world\"},\"arr\":[10,{\"k\":\"v\"}]}")]
    (testing "list-containers enumerates deterministic RFC 6901 pointers"
      (let [res (parser/list-containers-for reg :json doc {})]
        (is (result/ok? res))
        (let [ptrs (mapv :pointer (:value res))]
          (is (= ["" "/a~1b" "/a~1b/c~0d" "/arr" "/arr/0" "/arr/1" "/arr/1/k" "/b"] ptrs)))))

    (testing "extract-container canonicalizes subtrees via RFC 8785 JCS and unwraps scalar strings for rendered-text"
      (let [obj-res (parser/extract-container-for reg {:kind :json_pointer :pointer ""} doc {})
            str-res (parser/extract-container-for reg {:kind :json_pointer :pointer "/a~1b/c~0d"} doc {})]
        (is (result/ok? obj-res))
        (is (= "{\"a/b\":{\"c~d\":\"hello world\"},\"arr\":[10,{\"k\":\"v\"}],\"b\":2}"
               (:text (:value obj-res))))
        (is (= :verbatim (:normalization-mode (:value obj-res))))
        (is (result/ok? str-res))
        (is (= "\"hello world\"" (:text (:value str-res))))
        (is (= "hello world" (:rendered-text (:value str-res))))))

    (testing "render-plain-text unwraps scalar strings and canonicalizes non-strings"
      (is (= (result/ok "hello world")
             (parser/render-plain-text-for reg :json doc {:kind :json_pointer :pointer "/a~1b/c~0d"} {})))
      (is (= (result/ok "10")
             (parser/render-plain-text-for reg :json doc {:kind :json_pointer :pointer "/arr/0"} {}))))

    (testing "fail closed on invalid pointer, missing path, malformed UTF-8, and oversized inputs"
      (is (= :anchor/invalid-container
             (get-in (parser/extract-container-for reg {:kind :json_pointer :pointer "no-leading-slash"} doc {})
                     [:errors 0 :code])))
      (is (= :anchor/missing-container
             (get-in (parser/extract-container-for reg {:kind :json_pointer :pointer "/does/not/exist"} doc {})
                     [:errors 0 :code])))
      (is (= :json/invalid-utf8
             (get-in (parser/extract-container-for reg {:kind :json_pointer :pointer ""}
                                                   (byte-array [(unchecked-byte 0xff) (unchecked-byte 0xfe)])
                                                   {})
                     [:errors 0 :code])))
      (is (= :json/file-too-large
             (get-in (parser/extract-container-for reg {:kind :json_pointer :pointer ""} doc {:max-file-bytes 4})
                     [:errors 0 :code])))
      (is (= :json/ast-too-large
             (get-in (parser/extract-container-for reg {:kind :json_pointer :pointer ""} doc {:max-ast-nodes 2})
                     [:errors 0 :code]))))))

(deftest json-pointer-schema-and-drift-classification-test
  (testing "JsonPointerContainer schema accepts valid RFC 6901 pointers and rejects malformed pointers or extra keys"
    (is (result/ok? (schema/validate :citena/Container {:kind :json_pointer :pointer "/payload/0"})))
    (is (result/ok? (schema/validate :citena/Container {:kind :json_pointer :pointer ""})))
    (is (result/err? (schema/validate :citena/Container {:kind :json_pointer :pointer "missing-slash"})))
    (is (result/err? (schema/validate :citena/Container {:kind :json_pointer :pointer "/a" :extra true}))))

  (testing "JSON pointer container drift: outer churn/reordering -> ambient_update; inner change -> context_drift / quote_drift"
    (let [v1 "{\"meta\":{\"ts\":1},\"payload\":{\"status\":\"ready\",\"count\":3}}"
          v2-ambient "{\n  \"payload\": {\n    \"count\": 3,\n    \"status\": \"ready\"\n  },\n  \"meta\": {\n    \"ts\": 2\n  }\n}\n"
          v3-context "{\"meta\":{\"ts\":2},\"payload\":{\"status\":\"ready\",\"count\":4}}"
          v4-quote "{\"meta\":{\"ts\":2},\"payload\":{\"status\":\"stopped\",\"count\":4}}"
          pinned (api/pin v1 {:source_id "api-doc"
                              :container {:kind :json_pointer :pointer "/payload"}
                              :span {:exact "\"status\":\"ready\"" :match_mode :raw_markdown}})
          _ (is (result/ok? pinned))
          cit (:citation (:value pinned))
          sources {"api-doc" {:witness {:witness_id "w-1" :kind :local_file :path "api.txt"}
                              :path "api.txt"}}]
      (is (= :fresh (:status (drift/evaluate-citation cit sources (constantly v1)))))
      (is (= :ambient_update (:status (drift/evaluate-citation cit sources (constantly v2-ambient)))))
      (is (= :context_drift (:status (drift/evaluate-citation cit sources (constantly v3-context)))))
      (is (= :quote_drift (:status (drift/evaluate-citation cit sources (constantly v4-quote))))))))

(deftest api-parsers-override-seam-test
  (let [calls (atom 0)
        base-md (:markdown (parser/default-parsers))
        custom-md (reify parser/ContentParser
                    (list-containers [_ raw-bytes opts]
                      (swap! calls inc)
                      (parser/list-containers base-md raw-bytes opts))
                    (extract-container [_ raw-bytes selector opts]
                      (swap! calls inc)
                      (parser/extract-container base-md raw-bytes selector opts))
                    (render-plain-text [_ raw-bytes selector opts]
                      (swap! calls inc)
                      (parser/render-plain-text base-md raw-bytes selector opts)))
        doc "# Title\n\nAlpha beta gamma.\n"
        pinned (api/pin doc {:source_id "doc"
                             :container {:kind :paragraph :heading_path ["title"] :index 0}
                             :span {:exact "Alpha beta" :match_mode :raw_markdown}}
                        {:parsers {:markdown custom-md}})]
    (is (result/ok? pinned))
    (is (pos? @calls))
    (reset! calls 0)
    (let [v-res (api/verify {:sources {:schema_version 1
                                       :sources {"doc" {:witness {:witness_id "w-doc" :kind :local_file :path "doc.md"}
                                                        :path "doc.md"}}}
                             :citations {:schema_version 1
                                         :verification_status :verified
                                         :citations [(:citation (:value pinned))]}}
                            {:source-store {"doc" {"doc.md" (str doc "\nOuter edit.\n")}}
                             :parsers {:markdown custom-md}})]
      (is (result/ok? v-res))
      (is (true? (:passed? (:value v-res))))
      (is (= 1 @calls)))))

(deftest json-jcs-key-order-invariance-property-test
  (let [key-gen (gen/fmap #(apply str %)
                          (gen/vector (gen/elements (seq "abcdefghijklmnopqrstuvwxyz")) 1 6))
        val-gen (gen/one-of [gen/small-integer gen/boolean (gen/fmap str gen/string-alphanumeric)])
        map-gen (gen/map key-gen val-gen {:min-elements 1 :max-elements 6})
        prop-res
        (tc/quick-check
         30
         (prop/for-all [m map-gen]
                       (let [ks (vec (keys m))
                             rev-ks (vec (reverse ks))
                             json-a (str "{" (string/join "," (map #(str (json/generate-string %) ":" (json/generate-string (get m %))) ks)) "}")
                             json-b (str "{\n  " (string/join ",\n  " (map #(str (json/generate-string %) " : " (json/generate-string (get m %))) rev-ks)) "\n}")
                             res-a (json-parser/extract-container json-a {:kind :json_pointer :pointer ""})
                             res-b (json-parser/extract-container json-b {:kind :json_pointer :pointer ""})]
                         (and (result/ok? res-a)
                              (result/ok? res-b)
                              (= (:text (:value res-a)) (:text (:value res-b)))
                              (= (hash/sha256-bytes (:raw-bytes (:value res-a)))
                                 (hash/sha256-bytes (:raw-bytes (:value res-b))))
                              (= (hash/container-norm-sha256 :json_pointer (:text (:value res-a)))
                                 (hash/container-norm-sha256 :json_pointer (:text (:value res-b))))))))]
    (is (true? (:pass? prop-res)) (pr-str prop-res))))
