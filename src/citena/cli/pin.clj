(ns citena.cli.pin
  "CLI handler and selector flag parsers for `citena pin`."
  (:require
   [citena.api :as api]
   [citena.cli.common :as cli-common]
   [citena.cli.format :as cli-fmt]
   [citena.defaults :as defaults]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.shell.fs :as fs]
   [citena.shell.sources :as sources]
   [citena.yaml :as yaml]
   [clojure.string :as string]
   [medley.core :as medley]))

(def pin-spec
  (merge cli-common/project-config-spec
         cli-common/user-config-spec
         cli-common/source-mount-spec
         cli-common/capture-plugin-spec
         cli-common/normalizer-plugin-spec
         {:file {:ref "<path>" :coerce :string :desc "Direct offline UTF-8 source file path"}
          :url {:ref "<url>" :coerce :string :desc "Out-of-band URL to route and capture before offline pinning (requires --out)"}
          :out {:ref "<dir>" :coerce :string :desc "Target directory for vendored canonical snapshot (used with --url)"}
          :sources {:ref "<file>" :coerce :string :desc "Optional sources.yaml catalog for volatility profile and policy resolution"}
          :source-id {:ref "<ID>" :coerce :string :desc "Source ID for emitted citation (required with --source, --sources, and for pinning with --file)"}
          :path {:ref "<relpath>" :coerce :string :desc "Relative path inside --source root (or optional citation path with --file)"}
          :container-kind {:ref "<kind>" :coerce :string :desc "Markdown container kind (heading_section|paragraph|list_item|blockquote|fenced_code|table)"}
          :heading-path {:ref "<heading>" :coerce [:string] :desc "Markdown heading path segment (repeatable)"}
          :index {:ref "<N>" :coerce :long :desc "0-based Markdown container index"}
          :lang {:ref "<lang>" :coerce :string :desc "Fenced code block language filter"}
          :container-occurrence {:ref "<N>" :coerce :long :desc "1-based container occurrence"}
          :html-selector {:ref "<css>" :coerce :string :desc "Standard CSS selector for W3C css container"}
          :exclude {:ref "<css>" :coerce [:string] :desc "Standard CSS selector for excluded descendant widget (repeatable)"}
          :inherit-exclude {:coerce :boolean :desc "Inherit policy html_exclude selectors (pass --no-inherit-exclude or --inherit-exclude=false to opt out)"}
          :json-pointer {:ref "<ptr>" :coerce :string :desc "RFC 6901 JSON Pointer for json_pointer container"}
          :output-scope-file {:ref "<file>" :coerce :string :desc "YAML or JSON file declaring an output_scope map"}
          :scope-columns {:ref "<col>" :coerce [:string] :desc "1-based column index or header name for columns output_scope (repeatable or comma-separated)"}
          :scope-delimiter {:ref "<char|whitespace>" :coerce :string :desc "Delimiter for columns output_scope (default whitespace)"}
          :scope-header-row {:ref "<true|false|N>" :coerce :string :desc "Header row for columns output_scope (true, false, or 1-based row number)"}
          :scope-key-column {:ref "<col>" :coerce :string :desc "1-based index or header name for columns row filtering"}
          :scope-row-key {:ref "<value>" :coerce :string :desc "Exact literal row key value for columns row filtering"}
          :scope-join {:ref "<space|tab>" :coerce :string :desc "Column joiner for columns output_scope (default space)"}
          :scope-start {:ref "<marker>" :coerce :string :desc "Start marker for border_section output_scope"}
          :scope-end {:ref "<marker>" :coerce :string :desc "End marker for border_section output_scope"}
          :scope-prefix {:ref "<text>" :coerce :string :desc "Optional left border for border_section output_scope"}
          :scope-suffix {:ref "<text>" :coerce :string :desc "Optional right border for border_section output_scope"}
          :scope-occurrence {:ref "<N>" :coerce :long :desc "1-based occurrence for border_section output_scope"}
          :exact {:ref "<text>" :coerce :string :desc "Exact quoted substring for TextQuoteSelector"}
          :start {:ref "<text>" :coerce :string :desc "Start exact marker for RangeSelector startSelector"}
          :end {:ref "<text>" :coerce :string :desc "End exact marker for RangeSelector endSelector"}
          :prefix {:ref "<text>" :coerce :string :desc "Optional left border context"}
          :suffix {:ref "<text>" :coerce :string :desc "Optional right border context"}
          :occurrence {:ref "<N>" :coerce :long :desc "1-based span occurrence"}
          :match-mode {:ref "<raw_markdown|rendered_text>" :coerce :string :desc "Span match mode"}
          :normalizer {:ref "<ID>" :coerce :string :desc "Symbolic normalizer ID (builtin:<name> or cmd:<name>)"}
          :mode {:ref "<cite|transclude|diverge|absence>" :coerce :string :default "cite" :desc "Citation mode"}
          :auto-borders {:coerce :boolean :desc "Derive minimal surrogate-safe prefix/suffix borders (requires --occurrence)"}
          :list-containers {:coerce :boolean :desc "List addressable containers or matched HTML occurrences"}
          :preview {:coerce :boolean :desc "Preview extracted minimal kernel and digests"}
          :format cli-common/yaml-format-opt}))

(def ^:private pin-match-failure-codes
  #{:anchor/missing-container
    :anchor/ambiguous-container
    :anchor/missing-span
    :anchor/ambiguous-span
    :anchor/border-mismatch
    :scope/missing-border
    :scope/ambiguous-border
    :scope/border-mismatch
    :scope/row-not-found
    :pin/auto-borders-ambiguous})

(defn pin-error-response
  [fmt errors]
  (let [exit (if (and (seq errors)
                      (every? #(contains? pin-match-failure-codes (:code %)) errors))
               cli-common/exit-check-failed
               cli-common/exit-usage-or-io)]
    (merge {:exit exit}
           (cli-fmt/format-error-output fmt errors))))

(defn- parse-column-token
  [raw]
  (let [s (string/trim (str raw))]
    (if (re-matches #"^[1-9][0-9]*$" s)
      (Long/parseLong s)
      s)))

(defn- parse-columns-flag
  [raw-cols]
  (->> raw-cols
       (mapcat #(string/split (str %) #"," -1))
       (map string/trim)
       (remove empty?)
       (mapv parse-column-token)))

(defn- parse-header-row-flag
  [raw]
  (cond
    (nil? raw) (result/ok nil)
    (or (true? raw) (= "true" raw)) (result/ok true)
    (or (false? raw) (= "false" raw)) (result/ok false)
    (and (integer? raw) (pos? raw)) (result/ok (long raw))
    (re-matches #"^[1-9][0-9]*$" (str raw)) (result/ok (Long/parseLong (str raw)))
    :else (result/err :cli/invalid-args
                      (str "Invalid --scope-header-row value (expected true, false, or 1-based positive integer): "
                           (pr-str raw)))))

(defn- build-pin-output-scope
  [opts]
  (let [has-file? (some? (:output-scope-file opts))
        has-cols? (boolean (or (seq (:scope-columns opts))
                               (some? (:scope-delimiter opts))
                               (some? (:scope-header-row opts))
                               (some? (:scope-key-column opts))
                               (some? (:scope-row-key opts))
                               (some? (:scope-join opts))))
        has-border? (or (some? (:scope-start opts))
                        (some? (:scope-end opts))
                        (some? (:scope-prefix opts))
                        (some? (:scope-suffix opts))
                        (some? (:scope-occurrence opts)))
        mode-count (count (filter true? [has-file? has-cols? has-border?]))]
    (cond
      (> mode-count 1)
      (result/err :cli/conflicting-flags
                  "Specify at most one output_scope mode (--output-scope-file, --scope-columns, or --scope-start/--scope-end)")

      has-file?
      (result/let-ok [raw (cli-common/read-yaml-or-json-file (:output-scope-file opts))]
        (schema/validate :citena/OutputScope (schema/decode :citena/OutputScope raw)))

      has-cols?
      (let [cols (parse-columns-flag (:scope-columns opts))]
        (if (empty? cols)
          (result/err :cli/invalid-args "columns output_scope requires --scope-columns")
          (result/bind
           (parse-header-row-flag (:scope-header-row opts))
           (fn [hdr]
             (let [raw-delim (or (:scope-delimiter opts) "whitespace")
                   delim (if (= "whitespace" raw-delim) :whitespace raw-delim)
                   scope (medley/assoc-some {:kind :columns
                                             :delimiter delim
                                             :columns cols}
                                            :header_row hdr
                                            :key_column (some-> (:scope-key-column opts) parse-column-token)
                                            :row_key (:scope-row-key opts)
                                            :join (some-> (:scope-join opts) keyword))]
               (schema/validate :citena/OutputScope scope))))))

      has-border?
      (if (or (string/blank? (:scope-start opts))
              (string/blank? (:scope-end opts)))
        (result/err :cli/invalid-args
                    "border_section output_scope requires both --scope-start and --scope-end")
        (schema/validate :citena/OutputScope
                         (medley/assoc-some {:kind :border_section
                                             :start (:scope-start opts)
                                             :end (:scope-end opts)}
                                            :prefix (:scope-prefix opts)
                                            :suffix (:scope-suffix opts)
                                            :occurrence (:scope-occurrence opts))))

      :else
      (result/ok nil))))

(def ^:private markdown-container-kinds-str
  #{"heading_section" "paragraph" "list_item" "blockquote" "fenced_code" "table"})

(defn- build-pin-container
  [opts]
  (let [has-html? (some? (:html-selector opts))
        has-excl? (boolean (seq (:exclude opts)))
        has-inherit-flag? (contains? opts :inherit-exclude)
        has-json? (some? (:json-pointer opts))
        has-md? (boolean (or (some? (:container-kind opts))
                             (seq (:heading-path opts))
                             (some? (:index opts))
                             (some? (:lang opts))))
        list-mode? (boolean (:list-containers opts))
        mode-count (count (filter true? [(or has-html? has-excl? has-inherit-flag?) has-json? has-md?]))]
    (cond
      (> mode-count 1)
      (result/err :cli/conflicting-flags
                  "Specify at most one container mode (--html-selector, --json-pointer, or Markdown container flags)")

      (and has-excl? (not has-html?))
      (result/err :cli/invalid-args "--exclude requires --html-selector")

      (and has-inherit-flag? (not has-html?))
      (result/err :cli/invalid-args "--inherit-exclude requires --html-selector")

      has-html?
      (result/ok
       (medley/assoc-some {:kind :css
                           :value (:html-selector opts)}
                          :exclude (when has-excl? (vec (:exclude opts)))
                          :inherit_exclude (when (false? (:inherit-exclude opts)) false)
                          :occurrence (:container-occurrence opts)))

      has-json?
      (if (some? (:container-occurrence opts))
        (result/err :cli/invalid-args "--container-occurrence is not supported with --json-pointer")
        (schema/validate :citena/Container {:kind :json_pointer
                                            :pointer (:json-pointer opts)}))

      has-md?
      (let [ck (:container-kind opts)]
        (cond
          (and (nil? ck) (not list-mode?))
          (result/err :cli/invalid-args
                      "Markdown container selectors require --container-kind")

          (and (some? ck) (not (contains? markdown-container-kinds-str ck)))
          (result/err :cli/invalid-args
                      (str "Invalid --container-kind (expected one of "
                           (string/join ", " (sort markdown-container-kinds-str)) "): " ck))

          :else
          (result/ok
           (medley/assoc-some {}
                              :kind (some-> ck keyword)
                              :heading_path (when (seq (:heading-path opts)) (vec (:heading-path opts)))
                              :index (:index opts)
                              :lang (:lang opts)
                              :occurrence (:container-occurrence opts)))))

      (some? (:container-occurrence opts))
      (result/err :cli/invalid-args
                  "--container-occurrence requires --html-selector or --container-kind")

      :else
      (result/ok nil))))

(defn- build-pin-span
  [opts]
  (let [has-start? (some? (:start opts))
        has-end? (some? (:end opts))
        span (medley/assoc-some {}
                                :exact (:exact opts)
                                :startSelector (when has-start? {:exact (:start opts)})
                                :endSelector (when has-end? {:exact (:end opts)})
                                :prefix (:prefix opts)
                                :suffix (:suffix opts)
                                :occurrence (:occurrence opts)
                                :match_mode (some-> (:match-mode opts) keyword))]
    (when (seq span)
      span)))

(defn- load-pin-policy-inputs
  [opts]
  (result/let-ok [cfg (if-let [cfg-path (:config opts)]
                        (result/bind (fs/read-yaml-file cfg-path)
                                     #(defaults/resolve-config %))
                        (result/ok nil))
                  sources-catalog (if-let [sources-path (:sources opts)]
                                    (if (string/blank? (:source-id opts))
                                      (result/err :cli/missing-source-id
                                                  "citena pin with --sources requires --source-id <ID>")
                                      (result/let-ok [raw (fs/read-yaml-file sources-path)]
                                        (result/map-error-path
                                         (schema/validate :citena/SourcesCatalog
                                                          (schema/decode :citena/SourcesCatalog raw))
                                         [:sources])))
                                    (result/ok nil))]
    (result/ok {:sources-catalog sources-catalog
                :base-profiles (get-in cfg [:drift :profiles])
                :max-ignore-span-chars (get-in cfg [:limits :max_ignore_span_chars])})))

(defn- load-pin-source-bytes
  [opts inspect-only? sources-catalog run-capture-fn]
  (let [has-file? (some? (:file opts))
        has-source? (boolean (seq (:source opts)))
        has-url? (some? (:url opts))
        source-modes (count (filter true? [has-file? has-source? has-url?]))
        catalog-entry (when (and sources-catalog (some? (:source-id opts)))
                        (get-in sources-catalog [:sources (:source-id opts)]))]
    (cond
      (> source-modes 1)
      (result/err :cli/conflicting-flags
                  "Specify exactly one of --file, --source, or --url")

      (zero? source-modes)
      (result/err :cli/missing-source
                  "citena pin requires --file <PATH>, --source <ID=DIR> --source-id <ID> --path <RELPATH>, or --url <URL> --out <DIR>")

      has-url?
      (if (string/blank? (:out opts))
        (result/err :cli/missing-out
                    "citena pin --url requires --out <dir>")
        (result/map-ok
         (run-capture-fn opts)
         (fn [cap]
           {:bytes (:bytes cap)
            :source-id (or (when-not (string/blank? (:source-id opts)) (:source-id opts))
                           (:source_id cap))
            :path (:path cap)
            :capture (dissoc cap :bytes)})))

      has-file?
      (if (and (not inspect-only?) (string/blank? (:source-id opts)))
        (result/err :cli/missing-source-id
                    "Citation pinning with --file requires --source-id <ID> (omit --source-id only with --list-containers or --preview)")
        (result/map-ok
         (fs/read-utf8-file (:file opts))
         (fn [^String text]
           {:bytes (.getBytes text java.nio.charset.StandardCharsets/UTF_8)
            :source-id (:source-id opts)
            :path (:path opts)})))

      :else
      (let [sid (:source-id opts)
            rel-path (or (:path opts)
                         (:path catalog-entry)
                         (get-in catalog-entry [:witness :path]))]
        (cond
          (string/blank? sid)
          (result/err :cli/missing-source-id
                      "citena pin with --source requires --source-id <ID>")

          (string/blank? rel-path)
          (result/err :cli/missing-path
                      "citena pin with --source requires --path <RELPATH>")

          :else
          (result/bind
           (sources/open-source-store (:source opts)
                                      {:allowed-store-roots (:allow-store-root opts)
                                       :include-inventory? false})
           (fn [{:keys [source-store roots]}]
             (if-not (contains? roots sid)
               (result/err :cli/unknown-source-id
                           (str "Source ID " (pr-str sid) " was not mounted via --source"))
               (let [raw-bytes (source-store {:source-id sid :path rel-path})]
                 (if (nil? raw-bytes)
                   (result/err :fs/not-found
                               (str "Source file not found under --source " sid ": " rel-path))
                   (result/ok {:bytes raw-bytes
                               :source-id sid
                               :path rel-path})))))))))))

(defn handle-pin
  [run-capture-fn opts fmt]
  (if (and (:list-containers opts) (:preview opts))
    (cli-common/error-response fmt [(result/error :cli/conflicting-flags
                                                  "Specify either --list-containers or --preview, not both")])
    (let [inspect-only? (boolean (or (:list-containers opts) (:preview opts)))]
      (cli-common/result->cli-response
       fmt
       (result/let-ok [{:keys [sources-catalog base-profiles max-ignore-span-chars]}
                       (load-pin-policy-inputs opts)
                       {:keys [bytes source-id path capture]}
                       (load-pin-source-bytes opts inspect-only? sources-catalog run-capture-fn)
                       normalizers (cli-common/resolve-cli-normalizers opts)
                       [output-scope container]
                       (result/collect [(build-pin-output-scope opts)
                                        (build-pin-container opts)])
                       :let [policy-opts (medley/assoc-some {:normalizers normalizers}
                                                            :normalizer (:normalizer opts)
                                                            :sources-catalog sources-catalog
                                                            :source-id source-id
                                                            :base-profiles base-profiles
                                                            :max-ignore-span-chars max-ignore-span-chars)]]
         (if inspect-only?
           (result/let-ok [insp-val (api/inspect-source
                                     bytes
                                     (merge policy-opts
                                            (medley/assoc-some
                                             {:list-containers? (boolean (:list-containers opts))
                                              :preview? (boolean (:preview opts))}
                                             :output_scope output-scope
                                             :container container
                                             :match_mode (some-> (:match-mode opts) keyword))))]
             (case fmt
               "json" (result/ok (cli-fmt/format-json (medley/assoc-some insp-val :capture capture)))
               "human" (result/ok (cli-fmt/human-pin-inspect insp-val))
               (yaml/emit-string insp-val)))
           (result/let-ok [pin-val (api/pin
                                    bytes
                                    (medley/assoc-some {:source_id source-id
                                                        :mode (keyword (:mode opts))
                                                        :auto-borders (boolean (:auto-borders opts))}
                                                       :path path
                                                       :output_scope output-scope
                                                       :container container
                                                       :span (build-pin-span opts))
                                    policy-opts)]
             (if (= "json" fmt)
               (result/ok (cli-fmt/format-json (medley/assoc-some pin-val :capture capture)))
               (result/map-ok (yaml/emit-string (:citation pin-val))
                              #(if (= "human" fmt) (cli-fmt/human-pin-result pin-val %) %))))))
       (fn [out-str]
         {:exit cli-common/exit-ok :out out-str :err ""})
       pin-error-response))))
