(ns citena.pin
  "Pure offline citation pinning and minimal-kernel inspection engine across
  Markdown AST containers, raw HTML W3C `css` (`CssSelector`) + `exclude`
  containers, `local_cli` `output_scope` projections, whole-file anchors, and
  `mode: absence` citations.

  Performs zero filesystem or network I/O, shares exact resolution semantics
  with `citena.anchor`, validates every emitted citation against
  `:citena/Citation`, and round-trip verifies `:fresh` (`:unchanged`) via
  `citena.drift/evaluate-citation` before returning `{:ok true}`."
  (:require
   [citena.anchor :as anchor]
   [citena.drift :as drift]
   [citena.hash :as hash]
   [citena.html :as html]
   [citena.markdown :as markdown]
   [citena.normalizer :as normalizer]
   [citena.parser :as parser]
   [citena.policy :as policy]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.utf8 :as utf8]
   [medley.core :as medley]))

(def ^:private default-preview-chars 160)
(def ^:private default-max-auto-border-steps 128)
(def ^:private valid-modes #{:cite :transclude :diverge :absence})
(def ^:private valid-match-modes #{:raw_markdown :rendered_text})
(def ^:private absence-forbidden-statuses #{:verified :unverified})

(def ^:private default-policy-context
  {:sources-map nil
   :catalog-profiles nil
   :base-profiles nil
   :source-entry nil
   :effective-policy nil})

(defn- decode-span
  [span html-container?]
  (when (map? span)
    (let [decoded (schema/decode :citena/SpanSelector span)]
      (cond-> (if (some? (:match_mode decoded))
                decoded
                (assoc decoded :match_mode (if html-container? :rendered_text :raw_markdown)))
        (nil? (:prefix decoded)) (dissoc :prefix)
        (nil? (:suffix decoded)) (dissoc :suffix)
        (nil? (:occurrence decoded)) (dissoc :occurrence)))))

(defn- decode-container
  [container]
  (when (map? container)
    (let [decoded (schema/decode :citena/Container container)]
      (cond-> decoded
        (sequential? (:exclude decoded)) (update :exclude vec)
        (sequential? (:heading_path decoded)) (update :heading_path vec)
        (map? (:refinedBy decoded)) (update :refinedBy decode-span (= :css (:kind decoded)))))))

(defn- decode-output-scope
  [scope]
  (when (map? scope)
    (schema/decode :citena/OutputScope scope)))

(defn- summarize-markdown-container
  [c preview-chars]
  (medley/assoc-some {:address (:address c)
                      :kind (:kind c)
                      :byte_start (:byte-start c)
                      :byte_end (:byte-end c)
                      :text_preview (utf8/surrogate-safe-preview (:text c) preview-chars)
                      :rendered_text_preview (utf8/surrogate-safe-preview (:rendered-text c) preview-chars)
                      :container_exact_sha256 (hash/sha256-bytes (:raw-bytes c))
                      :container_norm_sha256 (hash/container-norm-sha256 (:kind c) (:text c))}
                     :heading_path (:heading-path c)
                     :index (:index c)
                     :lang (:lang c)))

(defn- filter-markdown-containers
  [containers filter-spec]
  (if-not (map? filter-spec)
    containers
    (let [{:keys [kind heading_path index lang]} filter-spec
          norm-hp (when (some? heading_path)
                    (mapv markdown/slugify-heading heading_path))]
      (filterv (fn [c]
                 (and (or (nil? kind) (= kind (:kind c)))
                      (or (nil? norm-hp)
                          (= norm-hp (:heading-path c))
                          (= norm-hp (:base-slug-path c)))
                      (or (nil? index) (= index (:index c)))
                      (or (nil? lang) (= lang (:lang c)))))
               containers))))

(defn- format-html-occurrence
  [occ ignore-spans scrub-opts]
  (let [invalid-entry (fn [err]
                        {:occurrence (:occurrence occ)
                         :valid false
                         :address (:address occ)
                         :byte_start (:byte-start occ)
                         :byte_end (:byte-end occ)
                         :error err})]
    (if-not (:valid? occ)
      (invalid-entry (:error occ))
      (let [scrub-res (anchor/scrub-container-node occ ignore-spans scrub-opts)]
        (if (result/err? scrub-res)
          (invalid-entry (first (:errors scrub-res)))
          (let [sc (:value scrub-res)
                text (:rendered-text sc)
                rule-counts (:ignore-span-counts sc)]
            (cond-> {:occurrence (:occurrence sc)
                     :valid true
                     :address (:address sc)
                     :byte_start (:byte-start sc)
                     :byte_end (:byte-end sc)
                     :exclude_counts (:exclude-counts sc)
                     :rendered_text text
                     :container_exact_sha256 (hash/sha256-bytes (:raw-bytes sc))
                     :container_norm_sha256 (hash/container-norm-sha256 :css text)}
              (seq rule-counts) (assoc :ignore_span_counts rule-counts))))))))

(defn- resolve-pin-policy-context
  [source-id check-policy opts]
  (let [catalog (:sources-catalog opts)
        sources-map (or (:sources catalog) (:sources opts))
        catalog-profiles (or (:profiles catalog) (:profiles opts))
        base-profiles (:base-profiles opts)
        max-span-chars (:max-ignore-span-chars opts)
        pol-opts (when (some? max-span-chars)
                   {:max-ignore-span-chars max-span-chars})
        empty-ctx (assoc default-policy-context :base-profiles base-profiles)]
    (cond
      (some? sources-map)
      (if-not (and (string? source-id) (pos? (count source-id)))
        (result/err :pin/missing-source-id
                    "Policy resolution with --sources requires a non-empty :source_id"
                    [:source_id])
        (result/let-ok [all-profiles (policy/validate-profiles catalog-profiles base-profiles pol-opts)
                        :let [entry (get sources-map source-id)]
                        _ (if (some? entry)
                            (result/ok entry)
                            (result/err :graph/dangling-source-id
                                        (str "Unknown source_id in sources catalog: " source-id)
                                        [:source_id]))
                        effective-policy
                        (policy/resolve-effective-policy
                         (medley/assoc-some {:all-profiles all-profiles
                                             :source-entry entry
                                             :citation (when (some? check-policy) {:check_policy check-policy})}
                                            :max-ignore-span-chars max-span-chars))]
          (result/ok (assoc empty-ctx
                            :sources-map sources-map
                            :catalog-profiles catalog-profiles
                            :all-profiles all-profiles
                            :source-entry entry
                            :effective-policy effective-policy))))

      (some? check-policy)
      (result/let-ok [_ (if (some? base-profiles)
                          (policy/validate-profiles nil base-profiles pol-opts)
                          (result/ok nil))
                      effective-policy
                      (policy/resolve-effective-policy
                       (medley/assoc-some {:profiles catalog-profiles
                                           :base-profiles base-profiles
                                           :citation {:check_policy check-policy}}
                                          :max-ignore-span-chars max-span-chars))]
        (result/ok (assoc empty-ctx
                          :catalog-profiles catalog-profiles
                          :effective-policy effective-policy)))

      (some? base-profiles)
      (result/map-ok (policy/validate-profiles nil base-profiles pol-opts)
                     (constantly empty-ctx))

      :else
      (result/ok empty-ctx))))

(defn inspect-source
  "Inspects offline UTF-8 `doc-input` (bytes or string) without mutating any
  files, supporting:
  - Markdown AST container listing (`:list-containers? true`) and single-container preview
  - Raw HTML W3C `css` (`CssSelector`) + `exclude` occurrence listing and minimal-kernel preview
  - `local_cli` `output_scope` projection preview
  - Whole-file preview with `file_sha256` and `snapshot_sha256` metadata
  - Optional `:sources-catalog` + `:source-id` volatility policy resolution."
  ([doc-input]
   (inspect-source doc-input {}))
  ([doc-input opts]
   (result/let-ok [{:keys [source-entry effective-policy]}
                   (resolve-pin-policy-context (or (:source-id opts) (:source_id opts))
                                               (:check_policy opts)
                                               opts)
                   :let [parsers (parser/resolve-parsers opts)
                         preview-chars (or (:preview-chars opts) default-preview-chars)
                         list-containers? (boolean (:list-containers? opts))
                         declared-container (or (decode-container (:container opts))
                                                (decode-container (:container source-entry)))
                         eval-container (if (some? effective-policy)
                                          (policy/effective-container declared-container effective-policy)
                                          declared-container)
                         output-scope (or (decode-output-scope (:output_scope opts))
                                          (decode-output-scope (:output_scope source-entry))
                                          (decode-output-scope (get-in source-entry [:witness :output_scope])))
                         is-html? (anchor/html-container? eval-container)
                         is-json? (or (= :json (:format opts))
                                      (= :json_pointer (:kind eval-container)))
                         ignore-spans (:ignore_spans effective-policy)
                         max-ignore-span-chars (:max-ignore-span-chars opts)
                         scrub-opts (when (some? max-ignore-span-chars)
                                      {:max-ignore-span-chars max-ignore-span-chars})
                         raw-mm (:match_mode opts)
                         match-mode (when (some? raw-mm) (schema/decode :citena/MatchMode raw-mm))
                         html-opts (select-keys opts [:max-file-bytes :max-ast-nodes])
                         active-normalizer (or (:normalizer opts)
                                               (:normalizer effective-policy)
                                               (:normalizer source-entry))
                         l2-opts (medley/assoc-some (merge {:parsers parsers} html-opts)
                                                    :normalizers (:normalizers opts)
                                                    :normalizer active-normalizer
                                                    :path (or (:path opts) (:path source-entry))
                                                    :witness (:witness source-entry)
                                                    :effective-policy effective-policy
                                                    :ignore-spans (when (seq ignore-spans) ignore-spans)
                                                    :max-ignore-span-chars max-ignore-span-chars)]
                   _ (cond
                       (and (some? match-mode) (not (contains? valid-match-modes match-mode)))
                       (result/err :anchor/invalid-match-mode
                                   (str "Invalid match_mode (expected :raw_markdown or :rendered_text): " (pr-str raw-mm))
                                   [:match_mode])

                       (and is-html? (= :raw_markdown match-mode))
                       (result/err :anchor/invalid-match-mode
                                   "css containers require match_mode :rendered_text (raw_markdown is forbidden)"
                                   [:match_mode])

                       :else (result/ok nil))
                   ^bytes raw-bytes (utf8/->utf8-bytes doc-input)
                   :let [file-sha (hash/sha256-bytes raw-bytes)]
                   scoped (if (some? output-scope)
                            (result/bind (parser/lookup-parser parsers :cli)
                                         #(parser/extract-container % raw-bytes output-scope opts))
                            (result/ok nil))]
     (let [scoped-text (:text scoped)
           ^bytes effective-bytes (anchor/scoped->effective-bytes raw-bytes scoped-text)
           base (cond-> {:file_sha256 file-sha
                         :snapshot_sha256 file-sha
                         :byte_length (alength raw-bytes)}
                  (some? output-scope) (assoc :output_scope output-scope
                                              :projected_text scoped-text)
                  (some? effective-policy) (assoc :effective_policy effective-policy))]
       (cond
         (and is-html? list-containers?)
         (result/map-ok
          (html/inspect-containers effective-bytes eval-container html-opts)
          (fn [{:keys [value exclude match-count occurrences]}]
            (merge base
                   {:mode :css
                    :value value
                    :exclude exclude
                    :effective_exclude exclude
                    :match_count match-count
                    :occurrences (mapv #(format-html-occurrence % ignore-spans scrub-opts) occurrences)})))

         (and is-json? list-containers?)
         (result/map-ok
          (parser/list-containers-for parsers :json effective-bytes html-opts)
          (fn [containers]
            (merge base
                   {:mode :json_document
                    :containers (mapv #(summarize-markdown-container % preview-chars) containers)})))

         (and list-containers? (not is-html?) (or (some? eval-container) (nil? output-scope)))
         (result/map-ok
          (parser/list-containers-for parsers :markdown effective-bytes html-opts)
          (fn [containers]
            (let [filtered (if (some? eval-container)
                             (filter-markdown-containers containers eval-container)
                             containers)]
              (merge base
                     {:mode :markdown_document
                      :containers (mapv #(summarize-markdown-container % preview-chars) filtered)}))))

         (or (some? eval-container) (some? output-scope))
         (result/map-ok
          (anchor/resolve-container-level
           raw-bytes
           {:output_scope output-scope :container eval-container}
           (cond-> l2-opts (some? scoped) (assoc :scoped scoped)))
          (fn [{:keys [container-node container-exact-sha256 container-norm-sha256
                       scoped-exact-sha256 ignore-span-counts]
                l2-scoped-text :scoped-text}]
            (cond
              is-html?
              (cond-> (merge base
                             {:mode :css
                              :container (:address container-node)
                              :effective_exclude (vec (:exclude container-node))
                              :occurrence (:occurrence container-node)
                              :match_count (:match-count container-node)
                              :exclude_counts (:exclude-counts container-node)
                              :byte_start (:byte-start container-node)
                              :byte_end (:byte-end container-node)
                              :rendered_text (:rendered-text container-node)
                              :kernel_text (:rendered-text container-node)
                              :container_exact_sha256 container-exact-sha256
                              :container_norm_sha256 container-norm-sha256})
                (seq ignore-span-counts) (assoc :ignore_span_counts ignore-span-counts))

              (some? container-node)
              (let [eff-mm (or match-mode :raw_markdown)
                    kernel (if (= :rendered_text eff-mm)
                             (:rendered-text container-node)
                             (:text container-node))
                    counts (if (= :rendered_text eff-mm)
                             (:rendered-ignore-span-counts container-node)
                             (:ignore-span-counts container-node))
                    mode-kw (if (= :json_pointer (:kind container-node))
                              :json_container
                              :markdown_container)]
                (cond-> (merge base
                               {:mode mode-kw
                                :container (:address container-node)
                                :match_mode eff-mm
                                :byte_start (:byte-start container-node)
                                :byte_end (:byte-end container-node)
                                :text (:text container-node)
                                :rendered_text (:rendered-text container-node)
                                :kernel_text kernel
                                :container_exact_sha256 container-exact-sha256
                                :container_norm_sha256 container-norm-sha256})
                  (seq counts) (assoc :ignore_span_counts counts)))

              :else
              (cond-> (merge base
                             {:mode :output_scope
                              :projected_text l2-scoped-text
                              :kernel_text l2-scoped-text
                              :quote_sha256 scoped-exact-sha256})
                (seq ignore-span-counts) (assoc :ignore_span_counts ignore-span-counts)))))

         :else
         (let [eff-mm (or match-mode :raw_markdown)]
           (result/let-ok [decoded (utf8/decode-utf8 effective-bytes (select-keys opts [:max-file-bytes]))
                           kernel (if (= :rendered_text eff-mm)
                                    (parser/render-plain-text-for parsers :markdown effective-bytes nil opts)
                                    (result/ok decoded))]
             (result/ok
              (merge base
                     {:mode :whole_file
                      :match_mode eff-mm
                      :text decoded
                      :kernel_text kernel
                      :quote_sha256 (hash/sha256-string kernel)})))))))))

(defn- step-left-code-point
  [^String s idx]
  (if (pos? (int idx))
    (- (int idx) (Character/charCount (.codePointBefore s (int idx))))
    0))

(defn- step-right-code-point
  [^String s idx]
  (let [n (.length s)
        i (int idx)]
    (if (< i n)
      (+ i (Character/charCount (.codePointAt s i)))
      n)))

(defn derive-auto-borders
  "Deterministically expands minimal surrogate-safe `:prefix` and `:suffix`
  borders around the 1-based `:occurrence` match of `span-spec` inside
  `target-text` until the span resolves uniquely without `:occurrence`.

  Fails closed with `:pin/invalid-auto-borders` if `:occurrence` is missing or
  `:pin/auto-borders-ambiguous` if no unique border within `max-steps` code
  points on either side distinguishes the occurrence."
  ([^String target-text span-spec]
   (derive-auto-borders target-text span-spec {}))
  ([^String target-text span-spec {:keys [max-auto-border-steps]
                                   :or {max-auto-border-steps default-max-auto-border-steps}}]
   (let [occ (:occurrence span-spec)]
     (if-not (and (integer? occ) (pos? occ))
       (result/err :pin/invalid-auto-borders
                   "auto-borders requires an explicit 1-based positive :occurrence"
                   [:span :occurrence])
       (result/let-ok [{:keys [kind-label unbordered-count matches]}
                       (anchor/find-span-matches target-text span-spec)
                       {m-start :start m-end :end}
                       (anchor/select-occurrence matches occ unbordered-count kind-label)]
         (if (== 1 (count matches))
           (let [clean (dissoc span-spec :occurrence)]
             (result/ok (cond-> clean
                          (empty? (:prefix clean)) (dissoc :prefix)
                          (empty? (:suffix clean)) (dissoc :suffix))))
           (let [init-prefix (or (:prefix span-spec) "")
                 init-suffix (or (:suffix span-spec) "")
                 base-span (dissoc span-spec :occurrence :prefix :suffix)
                 build-cand (fn [p s]
                              (cond-> base-span
                                (pos? (count p)) (assoc :prefix p)
                                (pos? (count s)) (assoc :suffix s)))
                 unique-at? (fn [p s]
                              (let [res (anchor/find-span-matches target-text (build-cand p s))]
                                (and (result/ok? res)
                                     (let [ms (get-in res [:value :matches])]
                                       (and (== 1 (count ms))
                                            (== m-start (:start (first ms)))
                                            (== m-end (:end (first ms))))))))]
             (loop [step 1
                    p-start (max 0 (- (int m-start) (.length ^String init-prefix)))
                    s-end (min (.length target-text) (+ (int m-end) (.length ^String init-suffix)))]
               (if (> step (long max-auto-border-steps))
                 (result/err :pin/auto-borders-ambiguous
                             (str "Could not derive unique prefix/suffix borders for occurrence " occ
                                  " within " max-auto-border-steps " code points")
                             [:span])
                 (let [next-p (step-left-code-point target-text p-start)
                       next-s (step-right-code-point target-text s-end)
                       can-left? (< next-p p-start)
                       can-right? (> next-s s-end)]
                   (if (and (not can-left?) (not can-right?))
                     (result/err :pin/auto-borders-ambiguous
                                 (str "Occurrence " occ " cannot be distinguished uniquely by prefix/suffix borders")
                                 [:span])
                     (let [cur-p (subs target-text p-start m-start)
                           cur-s (subs target-text m-end s-end)
                           cand-p (subs target-text next-p m-start)
                           cand-s (subs target-text m-end next-s)]
                       (cond
                         (and can-left? (unique-at? cand-p cur-s))
                         (result/ok (build-cand cand-p cur-s))

                         (and can-right? (unique-at? cur-p cand-s))
                         (result/ok (build-cand cur-p cand-s))

                         (and can-left? can-right? (unique-at? cand-p cand-s))
                         (result/ok (build-cand cand-p cand-s))

                         :else
                         (recur (inc step) next-p next-s))))))))))))))

(defn- emitted-container-address
  [explicit-container? declared-container container-node _effective-policy]
  (when (and explicit-container? (some? container-node))
    (if (= :css (:kind container-node))
      (cond-> {:kind :css
               :type "CssSelector"
               :value (:value container-node)}
        (seq (:exclude declared-container)) (assoc :exclude (vec (:exclude declared-container)))
        (false? (:inherit_exclude declared-container)) (assoc :inherit_exclude false)
        (or (some? (:occurrence declared-container)) (> (:match-count container-node) 1))
        (assoc :occurrence (:occurrence container-node))
        (some? (:refinedBy declared-container))
        (assoc :refinedBy (anchor/canonicalize-span-selector (:refinedBy declared-container))))
      (:address container-node))))

(defn pin
  "Deterministically pins a single unambiguous citation against offline UTF-8
  `doc-input` (bytes or string) with zero filesystem mutation.

  Verifies unambiguous resolution, computes exact nested-envelope `hashes` plus
  `snapshot_sha256`, validates the emitted map against `:citena/Citation`, and
  round-trip verifies `:fresh` (`:unchanged`) via `citena.drift/evaluate-citation`
  with `:check-mode :full` before returning `{:ok true}`.

  When `:sources-catalog` (or `:sources`) is supplied in `opts`, resolves the
  effective volatility profile and check policy for `:source_id` via
  `citena.policy/resolve-effective-policy`, applies inherited `html_exclude`
  additively without duplicating site-wide selectors into the emitted citation,
  and enforces `citena.policy/validate-citation-policy`.

  Returns `{:ok true :value {:citation ... :resolved ... :inspect ... :snapshot_sha256 ...}}`."
  ([doc-input spec]
   (pin doc-input spec {}))
  ([doc-input spec opts]
   (cond
     (not (map? spec))
     (result/err :pin/invalid-spec "Pin specification must be a map")

     (not (and (string? (:source_id spec)) (pos? (count (:source_id spec)))))
     (result/err :pin/missing-source-id
                 "Citation pinning requires a non-empty :source_id"
                 [:source_id])

     :else
     (let [source-id (:source_id spec)]
       (result/let-ok [{:keys [sources-map catalog-profiles base-profiles source-entry effective-policy]}
                       (resolve-pin-policy-context source-id (:check_policy spec) opts)
                       :let [parsers (parser/resolve-parsers opts)
                             path (:path spec)
                             mode (if (contains? spec :mode) (schema/decode :citena/Mode (:mode spec)) :cite)
                             v-status (when (contains? spec :verification_status)
                                        (schema/decode :citena/VerificationStatus (:verification_status spec)))
                             explicit-scope? (some? (:output_scope spec))
                             output-scope (or (decode-output-scope (:output_scope spec))
                                              (decode-output-scope (:output_scope source-entry))
                                              (decode-output-scope (get-in source-entry [:witness :output_scope])))
                             explicit-container? (some? (:container spec))
                             declared-container (or (decode-container (:container spec))
                                                    (decode-container (:container source-entry)))
                             eval-container (if (some? effective-policy)
                                              (policy/effective-container declared-container effective-policy)
                                              declared-container)
                             is-html? (anchor/html-container? eval-container)
                             span (decode-span (:span spec) is-html?)
                             has-refined-by? (map? (:refinedBy eval-container))
                             span-match-mode-only? (and (map? span) (empty? (dissoc span :match_mode)))
                             absence-whole-target? (and (= :absence mode)
                                                        (nil? output-scope)
                                                        (not has-refined-by?)
                                                        (or (nil? span) span-match-mode-only?))
                             top-mm (when (some? (:match_mode spec)) (schema/decode :citena/MatchMode (:match_mode spec)))
                             effective-mm (or (:match_mode span)
                                              (get-in eval-container [:refinedBy :match_mode])
                                              top-mm
                                              (if is-html? :rendered_text :raw_markdown))
                             auto-borders? (boolean (or (:auto-borders spec) (:auto_borders spec) (:auto-borders opts)))
                             html-opts (select-keys opts [:max-file-bytes :max-ast-nodes])
                             ignore-spans (:ignore_spans effective-policy)
                             max-ignore-span-chars (:max-ignore-span-chars opts)
                             explicit-normalizer (or (:normalizer spec)
                                                     (:normalizer opts)
                                                     (:normalizer effective-policy)
                                                     (:normalizer source-entry))
                             active-normalizer (or explicit-normalizer
                                                   (normalizer/default-normalizer-id-for-overlay
                                                    {:container eval-container
                                                     :output_scope output-scope
                                                     :witness (:witness source-entry)
                                                     :path path}))
                             resolve-opts (medley/assoc-some (merge {:parsers parsers} html-opts)
                                                             :normalizers (:normalizers opts)
                                                             :normalizer active-normalizer
                                                             :path path
                                                             :witness (:witness source-entry)
                                                             :effective-policy effective-policy
                                                             :ignore-spans (when (seq ignore-spans) ignore-spans)
                                                             :max-ignore-span-chars max-ignore-span-chars)]
                       _ (cond
                           (not (contains? valid-modes mode))
                           (result/err :pin/invalid-mode
                                       (str "Citation mode must be one of :cite, :transclude, :diverge, :absence; got "
                                            (pr-str (:mode spec)))
                                       [:mode])

                           (and (= :absence mode) (contains? absence-forbidden-statuses v-status))
                           (result/err :graph/invalid-absence-mode
                                       (str "Citation with mode absence is invalid for verification_status " (name v-status))
                                       [:mode])

                           (or (some? span) (some? top-mm))
                           (anchor/validate-match-mode effective-mm is-html?)

                           :else (result/ok nil))
                       _ (cond
                           (and auto-borders? (or (nil? span) span-match-mode-only?))
                           (result/err :pin/invalid-auto-borders
                                       "auto-borders requires a :span selector with an explicit :occurrence"
                                       [:span])

                           (and auto-borders? (not (and (integer? (:occurrence span)) (pos? (:occurrence span)))))
                           (result/err :pin/invalid-auto-borders
                                       "auto-borders requires an explicit 1-based positive :occurrence"
                                       [:span :occurrence])

                           (and (nil? span) (not has-refined-by?) (nil? output-scope) (not= :absence mode))
                           (result/err :anchor/invalid-span
                                       "Citation pinning requires :span (exact or startSelector/endSelector), :container.refinedBy, or :output_scope"
                                       [:span])

                           :else (result/ok nil))
                       ^bytes raw-bytes (utf8/->utf8-bytes doc-input)
                       :let [file-sha (hash/sha256-bytes raw-bytes)
                             l2-spec {:output_scope output-scope :container eval-container}]
                       {:keys [final-span pre-container-level]}
                       (if (or absence-whole-target? auto-borders?)
                         (result/let-ok [container-level (anchor/resolve-container-level raw-bytes l2-spec resolve-opts)
                                         target-text (anchor/resolve-level2-target-text container-level effective-mm resolve-opts)
                                         derived (if absence-whole-target?
                                                   (if (empty? target-text)
                                                     (result/err :anchor/invalid-span
                                                                 "Cannot pin mode: absence against empty target text"
                                                                 [:span])
                                                     (result/ok {:exact target-text :match_mode effective-mm}))
                                                   (derive-auto-borders target-text span
                                                                        (select-keys opts [:max-auto-border-steps])))]
                           (result/ok {:final-span derived
                                       :pre-container-level container-level}))
                         (result/ok {:final-span span
                                     :pre-container-level nil}))
                       _ (if (some? effective-policy)
                           (policy/validate-citation-policy
                            {:container declared-container
                             :output_scope output-scope
                             :span final-span
                             :hashes {:file_sha256 file-sha}}
                            effective-policy
                            (when (some? max-ignore-span-chars)
                              {:max-ignore-span-chars max-ignore-span-chars}))
                           (result/ok true))
                       :let [anchor-spec (medley/assoc-some {}
                                                            :output_scope output-scope
                                                            :container eval-container
                                                            :span final-span)]
                       {:keys [quote match_mode target_text span_offsets occurrence hashes] :as resolved}
                       (if (some? pre-container-level)
                         (result/let-ok [_ (anchor/validate-anchor-spec anchor-spec)]
                           (anchor/resolve-span-level file-sha pre-container-level anchor-spec resolve-opts))
                         (anchor/resolve-anchor raw-bytes anchor-spec resolve-opts))
                       :let [container-node (:container resolved)
                             emitted-container (emitted-container-address
                                                explicit-container?
                                                declared-container
                                                container-node
                                                effective-policy)
                             emitted-span (when (some? final-span)
                                            (anchor/canonicalize-span-selector final-span))
                             normalized-check-policy (when (some? (:check_policy spec))
                                                       (policy/normalize-policy-layer (:check_policy spec)))
                             citation (medley/assoc-some {:source_id source-id
                                                          :mode mode
                                                          :hashes hashes}
                                                         :verification_status v-status
                                                         :path path
                                                         :output_scope (when explicit-scope? output-scope)
                                                         :container emitted-container
                                                         :span emitted-span
                                                         :check_policy normalized-check-policy
                                                         :origin (some-> (:origin spec) (->> (schema/decode :citena/Origin)))
                                                         :disposition (some-> (:disposition spec) (->> (schema/decode :citena/Disposition)))
                                                         :reasons (when (seq (:reasons spec)) (:reasons spec))
                                                         :traces_to (when (seq (:traces_to spec))
                                                                      (mapv #(schema/decode :citena/TraceTarget %) (:traces_to spec)))
                                                         :release_range (:release_range spec)
                                                         :notes (:notes spec))]
                       valid-citation (schema/validate :citena/Citation citation)]
         (let [verify-sources (if (and (some? sources-map)
                                       (some? (get-in sources-map [source-id :snapshot :sha256])))
                                (assoc-in sources-map [source-id :snapshot :sha256] file-sha)
                                sources-map)
               drift-item (drift/evaluate-citation
                           valid-citation
                           verify-sources
                           (fn [_] raw-bytes)
                           (medley/assoc-some {:parsers parsers
                                               :strict? true
                                               :check-mode :full}
                                              :normalizers (:normalizers opts)
                                              :profiles catalog-profiles
                                              :base-profiles base-profiles
                                              :max-ignore-span-chars max-ignore-span-chars))]
           (if (and (= :fresh (:status drift-item))
                    (= :unchanged (:reason drift-item)))
             (let [inspect-summary
                   (cond-> {:file_sha256 file-sha
                            :snapshot_sha256 file-sha
                            :kernel_text target_text}
                     (some? effective-policy)
                     (assoc :effective_policy effective-policy)
                     (some? output-scope)
                     (assoc :output_scope output-scope
                            :projected_text (:scoped_text resolved))
                     (some? container-node)
                     (assoc :container (:address container-node)
                            :byte_start (:byte-start container-node)
                            :byte_end (:byte-end container-node)
                            :container_exact_sha256 (:container_exact_sha256 hashes)
                            :container_norm_sha256 (:container_norm_sha256 hashes))
                     (= :css (:kind container-node))
                     (assoc :effective_exclude (vec (:exclude container-node))
                            :exclude_counts (:exclude-counts container-node)
                            :match_count (:match-count container-node)
                            :occurrence (:occurrence container-node))
                     (seq (:ignore_span_counts resolved))
                     (assoc :ignore_span_counts (:ignore_span_counts resolved)))
                   resolved-summary
                   (cond-> {:quote quote
                            :match_mode match_mode
                            :span_offsets span_offsets
                            :occurrence occurrence
                            :verified_status (:status drift-item)
                            :verified_reason (:reason drift-item)}
                     (some? container-node)
                     (assoc :container (or emitted-container (:address container-node))))]
               (result/ok {:citation valid-citation
                           :resolved resolved-summary
                           :inspect inspect-summary
                           :snapshot_sha256 file-sha}))
             (result/err :pin/verification-failed
                         (str "Round-trip drift self-check did not evaluate to fresh/unchanged: "
                              (pr-str (select-keys drift-item [:status :reason :message])))
                         []))))))))
