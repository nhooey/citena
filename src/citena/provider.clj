(ns citena.provider
  "Pure offline canonical source provider resolution, declarative kernel
  projection over `citena.parser`, in-process `:source-providers` dispatch, and
  ordered execution attestation tier comparison.

  `presentation_url` is preserved strictly for display and provenance links and
  is never fetched or scraped."
  (:require
   [cheshire.core :as json]
   [citena.defaults :as defaults]
   [citena.hash :as hash]
   [citena.json-parser :as json-parser]
   [citena.parser :as parser]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.utf8 :as utf8]
   [clojure.string :as string]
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

(def ^:private cached-resolved-shipped-providers
  (delay
    (let [res (result/bind (defaults/shipped-providers) decode-provider-map)]
      (if (result/ok? res) (:value res) {}))))

(defn shipped-provider-descriptors
  "Returns the validated map of shipped provider descriptors (cached per process)."
  []
  @cached-resolved-shipped-providers)

(defn resolve-providers
  "Resolves and validates declarative provider descriptors across shipped
  `resources/citena/providers.yaml`, optional `:user-providers`, and optional
  `:project-providers` / `:providers` overrides."
  ([]
   (result/ok (shipped-provider-descriptors)))
  ([opts]
   (if (and (empty? (:user-providers opts))
            (empty? (:project-providers opts))
            (empty? (:providers opts)))
     (result/ok (shipped-provider-descriptors))
     (result/bind (defaults/shipped-providers)
                  (fn [shipped]
                    (let [merged (defaults/merge-layered-providers
                                  shipped
                                  (:user-providers opts)
                                  (or (:project-providers opts) (:providers opts)))]
                      (decode-provider-map merged)))))))

(defn- safe-get
  [m k]
  (try
    (get m k)
    (catch ClassCastException _
      nil)))

(defn- fetch-key
  [m k]
  (when (map? m)
    (let [v (safe-get m k)]
      (if (some? v) v (safe-get m (name k))))))

(defn provider-id-for-witness
  "Returns the effective string provider ID for `witness` (explicit `:provider`
  falling back to `:kind` name), or nil."
  [witness]
  (when (map? witness)
    (or (when-let [p (fetch-key witness :provider)]
          (if (keyword? p) (name p) (str p)))
        (when-let [k (fetch-key witness :kind)]
          (if (keyword? k) (name k) (str k))))))

(defn resolve-witness-descriptor
  "Looks up the provider descriptor for `witness` in `providers-map` (falling
  back to shipped provider descriptors when `providers-map` is nil), trying
  explicit `:provider` first and then `:kind`."
  ([witness]
   (resolve-witness-descriptor witness nil))
  ([witness providers-map]
   (when (map? witness)
     (let [pmap (or providers-map (shipped-provider-descriptors))
           pid (provider-id-for-witness witness)
           k-str (when-let [k (fetch-key witness :kind)]
                   (if (keyword? k) (name k) (str k)))]
       (or (when pid (get pmap pid))
           (when k-str (get pmap k-str)))))))

(def ^:private default-non-snapshot-kinds
  #{:local_file :bibliographic})

(defn snapshot-backed?
  "Returns true when `witness` is backed by a point-in-time snapshot according
  to its resolved provider descriptor's `:snapshot_backed` trait, falling back
  safely to domain-kind defaults (`false` for `:local_file` and `:bibliographic`,
  `true` otherwise)."
  ([witness]
   (snapshot-backed? witness nil))
  ([witness providers-map]
   (when (map? witness)
     (let [desc (resolve-witness-descriptor witness providers-map)]
       (if (boolean? (:snapshot_backed desc))
         (:snapshot_backed desc)
         (let [k (some-> (fetch-key witness :kind) keyword)]
           (and (some? k) (not (contains? default-non-snapshot-kinds k)))))))))

(defn code-ref-target?
  "Returns true when `witness` may be referenced by `code_ref` according to its
  resolved provider descriptor's `:code_ref_target` trait, falling back safely
  to `(= :vcs_file kind)`."
  ([witness]
   (code-ref-target? witness nil))
  ([witness providers-map]
   (when (map? witness)
     (let [desc (resolve-witness-descriptor witness providers-map)]
       (if (boolean? (:code_ref_target desc))
         (:code_ref_target desc)
         (= :vcs_file (some-> (fetch-key witness :kind) keyword)))))))

(defn conditional-http?
  "Returns true when `witness` supports conditional HTTP (`ETag` /
  `Last-Modified`) caching according to its resolved provider descriptor's
  `:conditional_http` trait, falling back to `false`."
  ([witness]
   (conditional-http? witness nil))
  ([witness providers-map]
   (when (map? witness)
     (let [desc (resolve-witness-descriptor witness providers-map)]
       (boolean (:conditional_http desc))))))

(defn- template-fields-for-witness
  [witness]
  (if (and (map? witness) (map? (:fields witness)))
    (merge (:fields witness) witness)
    witness))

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
        (expand-template-fields tpl (template-fields-for-witness witness)))))

(defn render-fetch-url
  "Returns the upstream fetch URL for `witness`, preferring explicit `:url` or
  `:presentation_url`, then expanding `descriptor`'s `:fetch_url_template` or
  `:presentation_url_template`, and finally falling back to the first entry in
  `:locators`."
  [witness descriptor]
  (when (map? witness)
    (let [fields (template-fields-for-witness witness)]
      (or (:url witness)
          (:presentation_url witness)
          (when-let [tpl (:fetch_url_template descriptor)]
            (expand-template-fields tpl fields))
          (when-let [tpl (:presentation_url_template descriptor)]
            (expand-template-fields tpl fields))
          (first (:locators witness))))))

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
            (result/let-ok [bs (utf8/->utf8-bytes raw-out)
                            decoded (utf8/decode-utf8 bs)]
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

(defn- extract-author-name
  [comment-map]
  (let [author (fetch-key comment-map :author)
        user (fetch-key comment-map :user)]
    (cond
      (string? author) author
      (map? author) (or (fetch-key author :username)
                        (fetch-key author :login)
                        (fetch-key author :name))
      (string? user) user
      (map? user) (or (fetch-key user :login)
                      (fetch-key user :username)
                      (fetch-key user :name))
      :else nil)))

(defn- normalize-thread-comment
  [idx raw-comment]
  (if-not (map? raw-comment)
    (result/err :provider/invalid-thread-snapshot
                "Thread snapshot comment must be a map"
                [:comments idx])
    (let [cid (or (fetch-key raw-comment :id)
                  (fetch-key raw-comment :message_id))
          author (extract-author-name raw-comment)
          created-at (fetch-key raw-comment :created_at)
          raw-body (fetch-key raw-comment :body)
          body (if (nil? raw-body) "" raw-body)]
      (result/ok {:id cid
                  :author author
                  :created_at created-at
                  :body body}))))

(defn- normalize-thread-labels
  [raw-labels]
  (cond
    (nil? raw-labels) nil
    (not (sequential? raw-labels)) raw-labels
    :else
    (->> raw-labels
         (map (fn [lbl]
                (cond
                  (string? lbl) lbl
                  (map? lbl) (fetch-key lbl :name)
                  :else lbl)))
         (filter #(and (string? %) (pos? (count %))))
         distinct
         sort
         vec)))

(defn normalize-thread-snapshot
  "Purely normalizes a raw forge thread JSON payload (string, byte array, or
  parsed map) into the canonical closed `:citena/ThreadSnapshot` envelope,
  stripping volatile fields (`reactions`, `updated_at`, viewer-specific flags,
  and transient API metadata) and serializing deterministically via RFC 8785
  JCS (`citena.hash/canonical-json`).

  Returns a `citena.result` holding `{:snapshot map :text jcs-str :bytes jcs-bytes}`."
  ([raw-input]
   (normalize-thread-snapshot raw-input {}))
  ([raw-input opts]
   (result/let-ok [parsed (if (map? raw-input)
                            (result/ok raw-input)
                            (result/bind
                             (json-parser/decode-json-input raw-input
                                                            (select-keys opts [:max-file-bytes]))
                             (fn [{:keys [text]}]
                               (json-parser/parse-json-strict text
                                                              (select-keys opts [:max-ast-nodes])))))]
     (if-not (map? parsed)
       (result/err :provider/invalid-thread-snapshot
                   "Thread snapshot payload must be a JSON object"
                   [:thread_snapshot])
       (let [raw-comments (fetch-key parsed :comments)]
         (if (and (some? raw-comments) (not (sequential? raw-comments)))
           (result/err :provider/invalid-thread-snapshot
                       "Thread snapshot :comments must be a JSON array"
                       [:comments])
           (result/let-ok [comments (result/collect
                                     (map-indexed normalize-thread-comment (or raw-comments [])))
                           :let [state (fetch-key parsed :state)
                                 state-reason (fetch-key parsed :state_reason)
                                 labels (normalize-thread-labels (fetch-key parsed :labels))
                                 draft (fetch-key parsed :draft)
                                 merged-at (fetch-key parsed :merged_at)
                                 raw-body (let [b (fetch-key parsed :body)]
                                            (if (some? b) b (fetch-key parsed :description)))
                                 body (if (nil? raw-body) "" raw-body)
                                 candidate (medley/assoc-some
                                            {:state state
                                             :body body
                                             :comments (vec comments)}
                                            :state_reason (when (and (string? state-reason)
                                                                     (not (string/blank? state-reason)))
                                                            state-reason)
                                            :labels labels
                                            :draft (when (some? draft) draft)
                                            :merged_at (when (and (string? merged-at)
                                                                  (not (string/blank? merged-at)))
                                                         merged-at))]
                           valid (schema/validate :citena/ThreadSnapshot candidate)]
             (let [jcs-str (hash/canonical-json valid)
                   jcs-bytes (.getBytes ^String jcs-str StandardCharsets/UTF_8)]
               (result/ok {:snapshot valid
                           :text jcs-str
                           :bytes jcs-bytes})))))))))

(defn- project-json-pointer
  [parsers provider-id proj ^bytes raw-bytes pres-url opts]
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
          :presentation_url pres-url))))))

(defn- project-declarative
  [source-entry provider-id descriptor ^bytes raw-bytes pres-url opts]
  (let [parsers (parser/resolve-parsers opts)
        proj (:projection descriptor)
        proj-kind (or (:kind proj) :raw)
        fmt (:format descriptor)]
    (case proj-kind
      :raw
      (result/map-ok
       (utf8/decode-utf8 raw-bytes (select-keys opts [:max-file-bytes]))
       (fn [text]
         (medley/assoc-some
          {:provider provider-id
           :format fmt
           :bytes raw-bytes
           :text text
           :projected? false}
          :presentation_url pres-url)))

      :json_pointer
      (project-json-pointer parsers provider-id proj raw-bytes pres-url opts)

      :thread_snapshot
      (let [container-kind (get-in source-entry [:container :kind])
            thread-json-mode? (or (= :thread-snapshot (:projection-mode opts))
                                  (= :json_pointer container-kind)
                                  (not= :markdown (:inner_format proj)))]
        (if thread-json-mode?
          (result/map-ok
           (normalize-thread-snapshot raw-bytes opts)
           (fn [{:keys [snapshot text bytes]}]
             (medley/assoc-some
              {:provider provider-id
               :format :json
               :bytes bytes
               :text text
               :thread_snapshot snapshot
               :projected? true}
              :presentation_url pres-url)))
          (project-json-pointer parsers
                                provider-id
                                (assoc proj :pointer (or (:pointer proj) "/body"))
                                raw-bytes
                                pres-url
                                opts)))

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
       (result/let-ok [bs (utf8/->utf8-bytes raw-input)
                       providers (resolve-providers opts)]
         (let [descriptor (resolve-witness-descriptor witness providers)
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
             (project-declarative source-entry pid descriptor bs pres-url opts)

             :else
             (result/err :provider/unknown-provider
                         (str "Unknown source provider: " pid)
                         [:witness :provider]))))))))

(defn thread-snapshot-provider?
  "Returns true when `witness` (or source entry containing `:witness`) resolves
  to a provider descriptor whose `:projection` `:kind` is `:thread_snapshot`."
  ([witness-or-entry]
   (thread-snapshot-provider? witness-or-entry {}))
  ([witness-or-entry opts]
   (let [witness (or (:witness witness-or-entry) witness-or-entry)]
     (when (map? witness)
       (let [providers-res (resolve-providers opts)]
         (when (result/ok? providers-res)
           (let [desc (resolve-witness-descriptor witness (:value providers-res))]
             (= :thread_snapshot (get-in desc [:projection :kind])))))))))

(defn projection-mode-for-overlay
  "Returns the effective projection mode keyword (`:thread-snapshot`,
  `:markdown`, or `:default`) for `overlay` under `opts`."
  [overlay opts]
  (let [witness (:witness overlay)]
    (if-not (map? witness)
      :default
      (let [providers-res (resolve-providers opts)]
        (if-not (result/ok? providers-res)
          :default
          (let [desc (resolve-witness-descriptor witness (:value providers-res))
                proj (:projection desc)
                container-kind (get-in overlay [:container :kind])]
            (cond
              (= :thread_snapshot (:kind proj))
              (if (or (= :thread-snapshot (:projection-mode opts))
                      (= :json_pointer container-kind)
                      (not= :markdown (:inner_format proj)))
                :thread-snapshot
                :markdown)

              (and (= :json_pointer (:kind proj))
                   (= :markdown (:inner_format proj)))
              :markdown

              :else :default)))))))

(defn should-project-overlay?
  "Returns true when `overlay` should be projected through `citena.provider`
  prior to anchor/drift evaluation:
  - Always true when a custom `:source-providers` callback matches the witness.
  - Always true when the witness's declarative provider uses `:thread_snapshot`
    projection (normalizing structured thread snapshots for `:json_pointer` or
    projecting `/body` for Markdown anchors).
  - True when the witness's declarative provider projects a JSON field into
    `:markdown` (such as `github_issue_comment`/`github_pr_comment` `/body`)
    and the overlay does not directly target `:json_pointer`."
  [overlay opts]
  (let [witness (:witness overlay)]
    (cond
      (not (map? witness)) false
      (some? (lookup-custom-provider (:source-providers opts) witness)) true
      :else
      (let [providers-res (resolve-providers opts)]
        (if (result/ok? providers-res)
          (let [desc (resolve-witness-descriptor witness (:value providers-res))
                proj (:projection desc)
                container-kind (get-in overlay [:container :kind])
                scope-kind (get-in overlay [:output_scope :kind])]
            (cond
              (= :thread_snapshot (:kind proj))
              true

              (or (= :json_pointer container-kind)
                  (= :json_pointer scope-kind))
              false

              :else
              (and (= :json_pointer (:kind proj))
                   (= :markdown (:inner_format proj)))))
          false)))))
