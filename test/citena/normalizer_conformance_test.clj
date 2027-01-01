(ns citena.normalizer-conformance-test
  "Shared cross-normalizer conformance suite exercising `spec/fixtures/normalizers/`
  identically across `builtin:jsoup` and `cmd:rs-trafilatura` (plus Markdown
  fixtures on `builtin:commonmark`).

  Validates every response against Draft 2020-12 `normalizer.schema.json`,
  repeat-run byte identity, CRLF-to-LF normalization, Unicode NFC and UTF-16
  surrogate safety, W3C `TextQuoteSelector` resolution, fail-closed binary
  diagnostics on malformed UTF-8 / empty extraction / `max_file_bytes` overflow,
  and `:normalizer/untrusted-command` trust-boundary enforcement."
  (:require
   [cheshire.core :as json]
   [citena.anchor :as anchor]
   [citena.api :as api]
   [citena.defaults :as defaults]
   [citena.hash :as hash]
   [citena.normalizer :as normalizer]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.shell.normalizer-cmd :as normalizer-cmd]
   [citena.utf8 :as utf8]
   [citena.yaml :as yaml]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]])
  (:import
   (com.networknt.schema InputFormat SchemaRegistry SpecificationVersion)
   (java.io ByteArrayOutputStream File)
   (java.nio.charset StandardCharsets)
   (java.nio.file Files)
   (java.text Normalizer Normalizer$Form)
   (java.util Base64 List)))

(def ^:private default-fixtures-dir "spec/fixtures/normalizers")
(def ^:private rs-trafilatura-id "cmd:rs-trafilatura")

(defn- discover-normalizer-fixture-dirs
  [fixtures-dir]
  (let [root (io/file fixtures-dir)]
    (if-not (.isDirectory root)
      []
      (->> (file-seq root)
           (filter #(= "case.yaml" (.getName ^File %)))
           (map #(.getParentFile ^File %))
           (sort-by #(.getPath ^File %))
           vec))))

(defn- read-case
  [^File dir]
  (let [case-file (io/file dir "case.yaml")
        parsed (yaml/parse-string (slurp case-file :encoding "UTF-8") {:key-fn keyword})]
    (when (result/err? parsed)
      (throw (ex-info (str "Failed parsing " (.getPath case-file))
                      {:errors (:errors parsed)})))
    (:value parsed)))

(def ^:private compiled-normalizer-schema
  (delay
    (let [schema-str (get (schema/export-json-schemas) "normalizer.schema.json")
          registry (SchemaRegistry/withDefaultDialect SpecificationVersion/DRAFT_2020_12)]
      (.getSchema registry ^String schema-str InputFormat/JSON))))

(defn- validate-against-json-schema!
  [label output-map]
  (let [json-str (json/generate-string output-map)
        errors (.validate @compiled-normalizer-schema ^String json-str InputFormat/JSON)]
    (when (seq errors)
      (throw (ex-info (str label " failed Draft 2020-12 normalizer.schema.json validation")
                      {:errors (mapv str errors)})))))

(defn- unpaired-surrogate?
  [^String s]
  (let [n (.length s)]
    (loop [i 0]
      (if (< i n)
        (let [ch (.charAt s i)]
          (cond
            (Character/isHighSurrogate ch)
            (if (and (< (inc i) n) (Character/isLowSurrogate (.charAt s (inc i))))
              (recur (+ i 2))
              true)

            (Character/isLowSurrogate ch)
            true

            :else
            (recur (inc i))))
        false))))

(defn- assert-true!
  [pred msg data]
  (when-not pred
    (throw (ex-info msg data))))

(defn- assert-eq!
  [msg expected actual]
  (when (not= expected actual)
    (throw (ex-info (str msg "\n  expected: " (pr-str expected) "\n  actual:   " (pr-str actual))
                    {:expected expected :actual actual}))))

(defn- crlf-bytes
  [^bytes raw]
  (-> (String. raw StandardCharsets/UTF_8)
      (string/replace "\r\n" "\n")
      (string/replace "\r" "\n")
      (string/replace "\n" "\r\n")
      (.getBytes StandardCharsets/UTF_8)))

(defn- run-binary-raw
  [bin-path ^bytes stdin-bytes]
  (let [pb (ProcessBuilder. ^List [(str bin-path)])
        proc (.start pb)
        out-baos (ByteArrayOutputStream.)
        err-baos (ByteArrayOutputStream.)
        out-f (future (.transferTo (.getInputStream proc) out-baos))
        err-f (future (.transferTo (.getErrorStream proc) err-baos))
        in-f (future
               (with-open [os (.getOutputStream proc)]
                 (.write os stdin-bytes)
                 (.flush os)))
        code (.waitFor proc)]
    @in-f
    @out-f
    @err-f
    {:exit code
     :stdout-bytes (.toByteArray out-baos)
     :stderr (String. (.toByteArray err-baos) StandardCharsets/UTF_8)}))

(defn- config-for-normalizer
  [case-spec norm-id]
  (let [base (cond-> {}
               (:url case-spec) (assoc :url (:url case-spec)))]
    (if (= normalizer/builtin-jsoup-id norm-id)
      (merge base (or (:jsoup_config case-spec) {}))
      base)))

(defn- verify-unicode-and-surrogates!
  [label norm-id out case-spec]
  (let [^String text (:canonical_text out)]
    (assert-true! (not (string/includes? text "\uFFFD"))
                  (str label " emitted U+FFFD replacement character")
                  {:normalizer norm-id})
    (assert-true! (not (unpaired-surrogate? text))
                  (str label " emitted unpaired UTF-16 surrogate in canonical_text")
                  {:normalizer norm-id})
    (when (and (:check_unicode_nfc case-spec)
               (= rs-trafilatura-id norm-id))
      (assert-true! (Normalizer/isNormalized text Normalizer$Form/NFC)
                    (str label " canonical_text is not Unicode NFC normalized")
                    {:normalizer norm-id}))
    (doseq [[idx env] (map-indexed vector (:envelopes out))]
      (let [^String env-text (:text env)]
        (assert-true! (not (string/includes? env-text "\r"))
                      (str label " envelope[" idx "] contained CR character")
                      {:normalizer norm-id :index idx})
        (assert-true! (not (string/includes? env-text "\uFFFD"))
                      (str label " envelope[" idx "] contained U+FFFD")
                      {:normalizer norm-id :index idx})
        (assert-true! (not (unpaired-surrogate? env-text))
                      (str label " envelope[" idx "] contained unpaired UTF-16 surrogate")
                      {:normalizer norm-id :index idx})))
    (when (:check_surrogate_safety case-spec)
      (doseq [limit (range 1 (min 80 (inc (.length text))))]
        (let [preview (utf8/surrogate-safe-preview text limit)]
          (assert-true! (not (unpaired-surrogate? preview))
                        (str label " surrogate-safe-preview split a surrogate pair at limit " limit)
                        {:normalizer norm-id :limit limit}))))))

(defn- verify-envelope-hashes!
  [label norm-id out]
  (let [text (:canonical_text out)]
    (assert-eq! (str label " doc_hash mismatch")
                (hash/sha256-string text)
                (:doc_hash out))
    (assert-true! (not (string/includes? text "\r"))
                  (str label " canonical_text contained CR character")
                  {:normalizer norm-id})
    (assert-true! (seq (:envelopes out))
                  (str label " expected at least one normalized envelope")
                  {:normalizer norm-id})
    (doseq [[idx env] (map-indexed vector (:envelopes out))]
      (when (and (some? (:byte_start env)) (some? (:byte_end env)))
        (assert-true! (<= (long (:byte_start env)) (long (:byte_end env)))
                      (str label " envelope[" idx "] byte_end < byte_start")
                      {:envelope env}))
      (when (= rs-trafilatura-id norm-id)
        (assert-eq! (str label " envelope[" idx "] exact_sha256 mismatch")
                    (hash/sha256-string (:text env))
                    (:exact_sha256 env))
        (let [kind (:kind env)
              expected-norm (if (or (contains? hash/prose-container-kinds kind)
                                    (contains? hash/line-sensitive-container-kinds kind))
                              (hash/container-norm-sha256 kind (:text env))
                              (hash/sha256-string (utf8/normalize-line-endings (:text env))))]
          (assert-eq! (str label " envelope[" idx "] norm_sha256 mismatch")
                      expected-norm
                      (:norm_sha256 env)))))))

(defn- verify-w3c-quotes!
  [label norm-id registry media-type raw-bytes cfg out case-spec]
  (doseq [[idx raw-q] (map-indexed vector (:expected_quotes case-spec))]
    (let [span-spec (cond-> {:type (or (:type raw-q) "TextQuoteSelector")
                             :exact (:exact raw-q)
                             :match_mode (keyword (or (:match_mode raw-q) "rendered_text"))}
                      (some? (:prefix raw-q)) (assoc :prefix (:prefix raw-q))
                      (some? (:suffix raw-q)) (assoc :suffix (:suffix raw-q)))
          span-res (anchor/resolve-span (:canonical_text out) span-spec)]
      (assert-true! (result/ok? span-res)
                    (str label " quote[" idx "] failed resolve-span: " (pr-str (:errors span-res)))
                    {:normalizer norm-id :quote span-spec :canonical_text (:canonical_text out)})
      (let [{:keys [quote start end]} (:value span-res)
            ctx (anchor/span-context (:canonical_text out) start end 12)]
        (assert-eq! (str label " quote[" idx "] resolved text mismatch")
                    (:exact raw-q)
                    quote)
        (assert-true! (not (unpaired-surrogate? (:prefix ctx)))
                      (str label " quote[" idx "] prefix split UTF-16 surrogate pair")
                      {:normalizer norm-id :context ctx})
        (assert-true! (not (unpaired-surrogate? (:suffix ctx)))
                      (str label " quote[" idx "] suffix split UTF-16 surrogate pair")
                      {:normalizer norm-id :context ctx}))
      (let [anchor-spec (cond-> {:span span-spec}
                          (contains? #{"text/html" "application/xhtml+xml"} media-type)
                          (assoc :container (cond-> {:kind :css
                                                     :type "CssSelector"
                                                     :value "body"}
                                              (seq (:css_exclude cfg))
                                              (assoc :exclude (vec (:css_exclude cfg))))))
            anchor-res (anchor/resolve-anchor raw-bytes
                                              anchor-spec
                                              {:normalizer norm-id
                                               :normalizers registry
                                               :media-type media-type})]
        (assert-true! (result/ok? anchor-res)
                      (str label " quote[" idx "] failed end-to-end anchor/resolve-anchor: "
                           (pr-str (:errors anchor-res)))
                      {:normalizer norm-id :quote span-spec})
        (assert-eq! (str label " quote[" idx "] anchor quote mismatch")
                    (:exact raw-q)
                    (get-in anchor-res [:value :quote]))
        (assert-eq! (str label " quote[" idx "] anchor normalizer hash tag mismatch")
                    norm-id
                    (get-in anchor-res [:value :hashes :normalizer]))))))

(defn- write-emitted-output!
  [emit-dir fixture-name norm-id output-map]
  (when emit-dir
    (let [safe-norm (string/replace norm-id #":" "_")
          out-file (io/file emit-dir (str fixture-name "__" safe-norm ".json"))]
      (.mkdirs (.getParentFile out-file))
      (spit out-file (str (hash/canonical-json output-map) "\n") :encoding "UTF-8"))))

(defn- run-fixture-for-normalizer!
  [^File dir case-spec norm-id registry emit-dir]
  (let [fixture-name (.getName dir)
        label (str fixture-name " [" norm-id "]")
        media-type (:media_type case-spec)
        raw-bytes (Files/readAllBytes (.toPath (io/file dir (:source case-spec))))
        cfg (config-for-normalizer case-spec norm-id)
        res1 (normalizer/normalize-with registry norm-id media-type raw-bytes cfg)]
    (assert-true! (result/ok? res1)
                  (str label " normalize-with failed: " (pr-str (:errors res1)))
                  {:normalizer norm-id :fixture fixture-name})
    (let [out1 (:value res1)
          canon1 (hash/canonical-json out1)]
      (assert-eq! (str label " metadata.normalizer_id mismatch")
                  norm-id
                  (get-in out1 [:metadata :normalizer_id]))
      (assert-true! (result/ok? (schema/validate :citena/NormalizerOutput out1))
                    (str label " failed Malli :citena/NormalizerOutput validation")
                    {:output out1})
      (validate-against-json-schema! label out1)
      (write-emitted-output! emit-dir fixture-name norm-id out1)

      (doseq [forbidden (:must_not_contain case-spec)]
        (assert-true! (not (string/includes? (:canonical_text out1) forbidden))
                      (str label " leaked forbidden boilerplate text: " (pr-str forbidden))
                      {:normalizer norm-id :forbidden forbidden}))

      (verify-envelope-hashes! label norm-id out1)
      (verify-unicode-and-surrogates! label norm-id out1 case-spec)

      (when (:check_repeat_byte_identity case-spec)
        (let [res2 (normalizer/normalize-with registry norm-id media-type raw-bytes cfg)]
          (assert-true! (result/ok? res2)
                        (str label " repeat run failed: " (pr-str (:errors res2)))
                        {:normalizer norm-id})
          (assert-eq! (str label " repeat-run canonical JSON byte identity mismatch")
                      canon1
                      (hash/canonical-json (:value res2)))))

      (when (:check_crlf_invariance case-spec)
        (let [res-crlf (normalizer/normalize-with registry norm-id media-type (crlf-bytes raw-bytes) cfg)]
          (assert-true! (result/ok? res-crlf)
                        (str label " CRLF run failed: " (pr-str (:errors res-crlf)))
                        {:normalizer norm-id})
          (let [out-crlf (:value res-crlf)]
            (assert-eq! (str label " CRLF-to-LF canonical_text mismatch")
                        (:canonical_text out1)
                        (:canonical_text out-crlf))
            (assert-eq! (str label " CRLF-to-LF doc_hash mismatch")
                        (:doc_hash out1)
                        (:doc_hash out-crlf))
            (assert-eq! (str label " CRLF-to-LF metadata mismatch")
                        (:metadata out1)
                        (:metadata out-crlf))
            (assert-true! (not (string/includes? (:canonical_text out-crlf) "\r"))
                          (str label " CRLF canonical_text contained CR character")
                          {:normalizer norm-id})
            (if (= rs-trafilatura-id norm-id)
              (assert-eq! (str label " CRLF-to-LF full canonical JSON byte identity mismatch")
                          canon1
                          (hash/canonical-json out-crlf))
              (let [strip-raw-pos (fn [out]
                                    (mapv #(select-keys % [:kind :selector :norm_sha256])
                                          (:envelopes out)))]
                (assert-eq! (str label " CRLF-to-LF envelope norm_sha256 mismatch")
                            (strip-raw-pos out1)
                            (strip-raw-pos out-crlf)))))))

      (verify-w3c-quotes! label norm-id registry media-type raw-bytes cfg out1 case-spec))))

(defn- verify-fail-closed-binary!
  [bin-path]
  (let [check-fail-closed!
        (fn [label ^bytes stdin-bytes expected-codes]
          (let [{:keys [exit stdout-bytes stderr]} (run-binary-raw bin-path stdin-bytes)
                trimmed-err (string/trim stderr)]
            (assert-true! (not (zero? exit))
                          (str label " expected non-zero exit, got 0")
                          {:exit exit :stderr stderr})
            (assert-eq! (str label " must emit zero bytes on stdout on error")
                        0
                        (alength ^bytes stdout-bytes))
            (assert-true! (not (string/blank? trimmed-err))
                          (str label " must emit structured diagnostic on stderr")
                          {:stderr stderr})
            (assert-true! (not (string/includes? trimmed-err "\n"))
                          (str label " stderr diagnostic must be a single line")
                          {:stderr stderr})
            (let [diag (json/parse-string trimmed-err true)]
              (assert-true! (contains? expected-codes (:code diag))
                            (str label " unexpected diagnostic code: " (pr-str diag))
                            {:expected expected-codes :actual diag})
              (assert-true! (and (string? (:message diag)) (not (string/blank? (:message diag))))
                            (str label " diagnostic missing non-blank message")
                            {:diag diag}))))]
    (check-fail-closed!
     "malformed-utf8-base64"
     (.getBytes (json/generate-string
                 {:protocol_version 1
                  :normalizer_id rs-trafilatura-id
                  :media_type "text/html"
                  :raw_bytes_base64 (.encodeToString (Base64/getEncoder)
                                                     (byte-array [(unchecked-byte 0xff)
                                                                  (unchecked-byte 0xfe)
                                                                  (unchecked-byte 0xfd)]))})
                StandardCharsets/UTF_8)
     #{"normalizer/invalid-utf8"})

    (check-fail-closed!
     "malformed-utf8-stdin"
     (byte-array [(unchecked-byte 0xff) (unchecked-byte 0xfe)])
     #{"normalizer/invalid-utf8"})

    (check-fail-closed!
     "empty-extraction"
     (.getBytes (json/generate-string
                 {:protocol_version 1
                  :normalizer_id rs-trafilatura-id
                  :media_type "text/html"
                  :raw_utf8 "<!doctype html><html><body><script>var x=1;</script><style>body{}</style></body></html>"})
                StandardCharsets/UTF_8)
     #{"normalizer/empty-extraction" "normalizer/extraction-failed"})

    (check-fail-closed!
     "max-file-bytes-overflow"
     (.getBytes (json/generate-string
                 {:protocol_version 1
                  :normalizer_id rs-trafilatura-id
                  :media_type "text/html"
                  :raw_utf8 "<!doctype html><html><body><article><p>Payload strictly exceeding max_file_bytes ceiling.</p></article></body></html>"
                  :config {:max_file_bytes 32}})
                StandardCharsets/UTF_8)
     #{"normalizer/file-too-large"})

    (check-fail-closed!
     "unsupported-media-type"
     (.getBytes (json/generate-string
                 {:protocol_version 1
                  :normalizer_id rs-trafilatura-id
                  :media_type "application/pdf"
                  :raw_utf8 "%PDF-1.7"})
                StandardCharsets/UTF_8)
     #{"normalizer/unsupported-media-type"})

    ;; Direct raw stdout byte identity on repeat execution of the binary.
    (let [req-bytes (.getBytes (json/generate-string
                                {:protocol_version 1
                                 :normalizer_id rs-trafilatura-id
                                 :media_type "text/html"
                                 :raw_utf8 "<!doctype html><html><head><title>NFD Check</title></head><body><article><h1>Unicode</h1><p>This cafe\u0301 test verifies NFC normalization and 🚀 surrogate preservation deterministically across repeat invocations.</p></article></body></html>"})
                               StandardCharsets/UTF_8)
          r1 (run-binary-raw bin-path req-bytes)
          r2 (run-binary-raw bin-path req-bytes)]
      (assert-eq! "rs-trafilatura NFD check exit code" 0 (:exit r1))
      (assert-eq! "rs-trafilatura repeat raw stdout byte identity"
                  (String. ^bytes (:stdout-bytes r1) StandardCharsets/UTF_8)
                  (String. ^bytes (:stdout-bytes r2) StandardCharsets/UTF_8))
      (let [parsed (json/parse-string (String. ^bytes (:stdout-bytes r1) StandardCharsets/UTF_8) true)]
        (assert-true! (string/includes? (:canonical_text parsed) "caf\u00e9")
                      "rs-trafilatura must normalize NFD input to NFC"
                      {:canonical_text (:canonical_text parsed)})
        (assert-true! (not (string/includes? (:canonical_text parsed) "cafe\u0301"))
                      "rs-trafilatura must not leave NFD decomposed sequences in canonical_text"
                      {:canonical_text (:canonical_text parsed)})))))

(defn- verify-untrusted-manifest-rejection!
  []
  (let [cfg-res (defaults/validate-override
                 {:normalizer_commands {"cmd:rs-trafilatura" ["/bin/echo"]}})
        src-res (api/load-project
                 {:sources {:schema_version 1
                            :normalizer_commands {"cmd:rs-trafilatura" ["/bin/echo"]}
                            :sources {}}})]
    (assert-true! (and (result/err? cfg-res)
                       (= :normalizer/untrusted-command (-> cfg-res :errors first :code)))
                  "project citena.yaml declaring normalizer_commands must fail closed with :normalizer/untrusted-command"
                  {:result cfg-res})
    (assert-true! (and (result/err? src-res)
                       (= :normalizer/untrusted-command (-> src-res :errors first :code)))
                  "project sources.yaml declaring normalizer_commands must fail closed with :normalizer/untrusted-command"
                  {:result src-res})))

(defn run-normalizer-conformance!
  "Executes the shared normalizer conformance suite under `fixtures-dir`.

  When `:require-rs-trafilatura?` is true, fails closed if
  `CITENA_NORMALIZER_RS_TRAFILATURA` is unset; otherwise runs `cmd:rs-trafilatura`
  whenever it is configured in the environment."
  [{:keys [fixtures-dir require-rs-trafilatura? emit-outputs-dir]
    :or {fixtures-dir default-fixtures-dir
         require-rs-trafilatura? false}}]
  (let [dirs (discover-normalizer-fixture-dirs fixtures-dir)
        _ (assert-true! (seq dirs)
                        (str "No normalizer conformance fixtures found under " fixtures-dir)
                        {:fixtures-dir fixtures-dir})
        env-bin (System/getenv "CITENA_NORMALIZER_RS_TRAFILATURA")
        has-rs-traf? (and (string? env-bin) (not (string/blank? env-bin)))
        _ (when (and require-rs-trafilatura? (not has-rs-traf?))
            (throw (ex-info "CITENA_NORMALIZER_RS_TRAFILATURA is required for normalizer conformance"
                            {})))
        cmd-reg-res (if has-rs-traf?
                      (normalizer-cmd/build-normalizer-registry {:user-config-path false})
                      (result/ok {}))
        _ (assert-true! (result/ok? cmd-reg-res)
                        (str "Failed building external normalizer registry: " (pr-str (:errors cmd-reg-res)))
                        {:errors (:errors cmd-reg-res)})
        registry (normalizer/resolve-normalizers {:normalizers (:value cmd-reg-res)})
        executed (atom 0)]
    (when has-rs-traf?
      (assert-true! (contains? registry rs-trafilatura-id)
                    "CITENA_NORMALIZER_RS_TRAFILATURA env var did not register cmd:rs-trafilatura"
                    {:registered (keys registry)})
      (verify-fail-closed-binary! env-bin))
    (verify-untrusted-manifest-rejection!)
    (doseq [^File dir dirs]
      (let [case-spec (read-case dir)
            norm-ids (:normalizers case-spec)]
        (doseq [norm-id norm-ids]
          (when (or (not= rs-trafilatura-id norm-id) has-rs-traf?)
            (run-fixture-for-normalizer! dir case-spec norm-id registry emit-outputs-dir)
            (swap! executed inc)))))
    {:fixtures (count dirs)
     :runs @executed
     :rs-trafilatura? has-rs-traf?}))

(deftest normalizer-conformance-suite-test
  (testing "shared spec/fixtures/normalizers/ conformance suite"
    (let [summary (run-normalizer-conformance! {:fixtures-dir default-fixtures-dir
                                                :require-rs-trafilatura? false})]
      (is (pos? (:fixtures summary)))
      (is (pos? (:runs summary))))))

(defn -main
  "Standalone normalizer conformance runner:
  `--fixtures <dir> [--require-rs-trafilatura] [--emit-outputs-dir <dir>]`."
  [& args]
  (let [opts (loop [rem args
                    acc {:fixtures-dir default-fixtures-dir
                         :require-rs-trafilatura? false
                         :emit-outputs-dir nil}]
               (cond
                 (empty? rem) acc
                 (= "--fixtures" (first rem))
                 (recur (drop 2 rem) (assoc acc :fixtures-dir (second rem)))
                 (= "--require-rs-trafilatura" (first rem))
                 (recur (rest rem) (assoc acc :require-rs-trafilatura? true))
                 (= "--emit-outputs-dir" (first rem))
                 (recur (drop 2 rem) (assoc acc :emit-outputs-dir (second rem)))
                 :else
                 (throw (ex-info (str "Unknown argument: " (first rem)) {:args args}))))
        summary (run-normalizer-conformance! opts)]
    (println (str "Normalizer conformance OK ("
                  (:fixtures summary) " fixtures, "
                  (:runs summary) " normalizer runs, rs-trafilatura="
                  (:rs-trafilatura? summary) ")"))
    (shutdown-agents)))
