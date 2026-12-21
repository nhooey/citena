(ns citena.provider
  "Pure offline canonical source provider resolution, declarative kernel
  projection over `citena.parser`, in-process `:source-providers` dispatch, and
  ordered execution attestation tier comparison.

  `presentation_url` is preserved strictly for display and provenance links and
  is never fetched or scraped."
  (:require
   [cheshire.core :as json]
   [citena.defaults :as defaults]
   [citena.markdown :as markdown]
   [citena.parser :as parser]
   [citena.result :as result]
   [citena.schema :as schema]
   [medley.core :as medley])
  (:import
   (java.nio.charset StandardCharsets)))

(def attestation-tiers
  "Ordered execution attestation trust tiers from lowest to highest."
  [:local_claimed :local_reproducible :ci_logged :ci_signed])

(def attestation-tier->rank
  "Maps each canonical attestation tier keyword to its ascending numeric rank."
  (into {} (map-indexed (fn [idx tier] [tier idx])) attestation-tiers))

(defn attestation-rank
  "Returns the ascending numeric trust rank (`0..3`) for an attestation tier
  keyword/string, `:citena/Attestation` map, or witness map containing
  `:attestation`, or `nil` when absent or unrecognized."
  [x]
  (let [tier (cond
               (keyword? x) x
               (string? x) (keyword x)
               (map? x) (let [t (or (:tier x)
                                    (get-in x [:attestation :tier])
                                    (get-in x [:witness :attestation :tier]))]
                          (if (string? t) (keyword t) t))
               :else nil)]
    (get attestation-tier->rank tier)))

(defn compare-attestation
  "Compares two attestation tiers/maps by trust rank (`nil` sorts below all
  valid tiers)."
  [a b]
  (compare (or (attestation-rank a) -1)
           (or (attestation-rank b) -1)))

(defn meets-min-attestation?
  "Returns true when `actual` attestation (or tier/witness) meets or exceeds
  `min-tier`."
  [actual min-tier]
  (let [r-actual (attestation-rank actual)
        r-min (attestation-rank min-tier)]
    (and (some? r-actual)
         (some? r-min)
         (>= r-actual r-min))))

(defn- decode-provider-map
  [raw-providers]
  (reduce (fn [acc provider-id]
            (result/bind acc
                         (fn [m]
                           (let [decoded (schema/decode :citena/ProviderDescriptor (get raw-providers provider-id))
                                 v-res (schema/validate :citena/ProviderDescriptor decoded)]
                             (if (result/err? v-res)
                               (result/map-error-path v-res [:providers provider-id])
                               (result/ok (assoc m provider-id (:value v-res))))))))
          (result/ok {})
          (sort (keys raw-providers))))

(defn resolve-providers
  "Resolves and validates declarative provider descriptors across shipped
  `resources/citena/providers.yaml`, optional `:user-providers`, and optional
  `:project-providers` / `:providers` overrides."
  ([]
   (resolve-providers {}))
  ([opts]
   (result/bind (defaults/shipped-providers)
                (fn [shipped]
                  (let [merged (defaults/merge-layered-providers
                                shipped
                                (:user-providers opts)
                                (or (:project-providers opts) (:providers opts)))]
                    (decode-provider-map merged))))))

(defn provider-id-for-witness
  "Returns the effective string provider ID for `witness` (explicit `:provider`
  falling back to `:kind` name), or nil."
  [witness]
  (when (map? witness)
    (or (:provider witness)
        (when-let [k (:kind witness)]
          (name k)))))

(defn- expand-template-fields
  "Expands `{field}` placeholders in `template` using stringified values from
  `fields-map`, returning nil if any placeholder key is missing."
  [^String template fields-map]
  (when (and (string? template) (map? fields-map))
    (let [len (.length template)
          sb (StringBuilder. len)]
      (loop [i 0]
        (if (< i len)
          (let [ch (.charAt template i)]
            (if (= ch \{)
              (let [close (.indexOf template "}" (inc i))]
                (if (neg? close)
                  nil
                  (let [k-str (subs template (inc i) close)
                        v (or (get fields-map (keyword k-str))
                              (get fields-map k-str))]
                    (when (some? v)
                      (.append sb (str v))
                      (recur (inc close))))))
              (do
                (.append sb ch)
                (recur (inc i)))))
          (.toString sb))))))

(defn render-presentation-url
  "Returns the display/provenance `presentation_url` for `witness`, preferring
  an explicit `:presentation_url` on `witness` and otherwise expanding the
  provider descriptor's `:presentation_url_template`."
  [witness descriptor]
  (or (:presentation_url witness)
      (when-let [tpl (:presentation_url_template descriptor)]
        (expand-template-fields tpl witness))))

(defn lookup-custom-provider
  "Looks up an in-process Clojure provider function in `:source-providers` by
  provider ID (string or keyword) or witness kind."
  [source-providers witness]
  (when (and (map? source-providers) (map? witness))
    (let [pid (provider-id-for-witness witness)
          wkind (:kind witness)]
      (or (when pid (get source-providers pid))
          (when pid (get source-providers (keyword pid)))
          (when wkind (get source-providers wkind))
          (when wkind (get source-providers (name wkind)))))))

(defn- normalize-custom-result
  [provider-id pres-url res]
  (cond
    (not (and (map? res) (contains? res :ok)))
    (result/err :provider/invalid-result
                (str "Custom source provider " (pr-str provider-id)
                     " must return a citena.result envelope")
                [:source-providers provider-id])

    (result/err? res)
    res

    :else
    (let [v (:value res)]
      (if-not (map? v)
        (result/err :provider/invalid-result
                    (str "Custom source provider " (pr-str provider-id)
                         " must return a map value")
                    [:source-providers provider-id])
        (let [raw-out (or (:bytes v) (:text v))]
          (if (nil? raw-out)
            (result/err :provider/invalid-result
                        (str "Custom source provider " (pr-str provider-id)
                             " must return :bytes or :text")
                        [:source-providers provider-id])
            (result/let-ok [bs (markdown/->utf8-bytes raw-out)
                            decoded (markdown/decode-utf8 bs)]
              (result/ok
               (medley/assoc-some
                {:provider provider-id
                 :format (or (:format v) :markdown)
                 :bytes bs
                 :text decoded
                 :projected? true}
                :container (:container v)
                :presentation_url (or (:presentation_url v) pres-url))))))))))

(defn- json-string->markdown-bytes
  [^String canonical-json-str]
  (let [parsed (try
                 (json/parse-string canonical-json-str)
                 (catch Exception _ canonical-json-str))
        text (if (string? parsed) parsed canonical-json-str)]
    {:text text
     :bytes (.getBytes ^String text StandardCharsets/UTF_8)}))

(defn- project-declarative
  [provider-id descriptor ^bytes raw-bytes pres-url opts]
  (let [parsers (parser/resolve-parsers opts)
        proj (:projection descriptor)
        proj-kind (or (:kind proj) :raw)
        fmt (:format descriptor)]
    (case proj-kind
      :raw
      (result/map-ok
       (markdown/decode-utf8 raw-bytes (select-keys opts [:max-file-bytes]))
       (fn [text]
         (medley/assoc-some
          {:provider provider-id
           :format fmt
           :bytes raw-bytes
           :text text
           :projected? false}
          :presentation_url pres-url)))

      :json_pointer
      (let [ptr (or (:pointer proj) "")
            selector {:kind :json_pointer :pointer ptr}]
        (result/map-ok
         (parser/extract-container-for parsers selector raw-bytes opts)
         (fn [node]
           (if (= :markdown (:inner_format proj))
             (let [{:keys [text bytes]} (json-string->markdown-bytes (:text node))]
               (medley/assoc-some
                {:provider provider-id
                 :format :markdown
                 :bytes bytes
                 :text text
                 :container node
                 :projected? true}
                :presentation_url pres-url))
             (medley/assoc-some
              {:provider provider-id
               :format :json
               :bytes (:raw-bytes node)
               :text (:text node)
               :container node
               :projected? true}
              :presentation_url pres-url)))))

      :html_element
      (let [selector (medley/assoc-some {:kind :html_element
                                         :selector (:selector proj)}
                                        :exclude (when (seq (:exclude proj)) (:exclude proj)))]
        (result/map-ok
         (parser/extract-container-for parsers selector raw-bytes opts)
         (fn [node]
           (medley/assoc-some
            {:provider provider-id
             :format :html
             :bytes (:raw-bytes node)
             :text (:text node)
             :container node
             :projected? true}
            :presentation_url pres-url))))

      (result/err :provider/unsupported-projection
                  (str "Unsupported declarative projection kind " (pr-str proj-kind)
                       " for provider " (pr-str provider-id))
                  [:providers provider-id :projection :kind]))))

(defn project-source
  "Projects offline vendored canonical bytes for `source-entry` into canonical
  bytes/text through either an in-process `:source-providers` callback in
  `opts` or a declarative provider descriptor over `citena.parser`.

  Never fetches or scrapes `presentation_url`."
  ([source-entry raw-input]
   (project-source source-entry raw-input {}))
  ([source-entry raw-input opts]
   (let [witness (or (:witness source-entry) source-entry)
         pid (provider-id-for-witness witness)]
     (if-not (and (map? witness) (string? pid))
       (result/err :provider/missing-witness
                   "Source entry must contain a witness with :kind or :provider"
                   [:witness])
       (result/let-ok [bs (markdown/->utf8-bytes raw-input)
                       providers (resolve-providers opts)]
         (let [descriptor (get providers pid)
               pres-url (render-presentation-url witness descriptor)
               custom-fn (lookup-custom-provider (:source-providers opts) witness)]
           (cond
             (ifn? custom-fn)
             (normalize-custom-result pid pres-url (custom-fn source-entry bs opts))

             (some? custom-fn)
             (result/err :provider/invalid-provider
                         (str "Registered :source-providers entry for " (pr-str pid) " must be a function")
                         [:source-providers pid])

             (some? descriptor)
             (project-declarative pid descriptor bs pres-url opts)

             :else
             (result/err :provider/unknown-provider
                         (str "Unknown source provider: " pid)
                         [:witness :provider]))))))))

(defn should-project-overlay?
  "Returns true when `overlay` should be projected through `citena.provider`
  prior to anchor/drift evaluation:
  - Always true when a custom `:source-providers` callback matches the witness.
  - True when the witness's declarative provider projects a JSON field into
    `:markdown` (such as `github_issue`/`github_pr`/`github_pr_comment` `/body`)
    and the overlay does not directly target `:json_pointer`."
  [overlay opts]
  (let [witness (:witness overlay)]
    (cond
      (not (map? witness)) false
      (some? (lookup-custom-provider (:source-providers opts) witness)) true
      :else
      (let [container-kind (get-in overlay [:container :kind])
            scope-kind (get-in overlay [:output_scope :kind])]
        (if (or (= :json_pointer container-kind)
                (= :json_pointer scope-kind))
          false
          (let [providers-res (resolve-providers opts)]
            (if (result/ok? providers-res)
              (let [pid (provider-id-for-witness witness)
                    proj (get-in (:value providers-res) [pid :projection])]
                (and (= :json_pointer (:kind proj))
                     (= :markdown (:inner_format proj))))
              false)))))))
