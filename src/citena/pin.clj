(ns citena.pin
  "Pure offline citation pinning and minimal-kernel inspection engine across
  Markdown AST containers, raw HTML `html_element` + `exclude` containers,
  `local_cli` `output_scope` projections, whole-file anchors, and `mode: absence`
  citations.

  Performs zero filesystem or network I/O, shares exact resolution semantics
  with `citena.anchor`, validates every emitted citation against
  `:citena/Citation`, and round-trip verifies `:fresh` (`:unchanged`) via
  `citena.drift/evaluate-citation` before returning `{:ok true}`."
  (:require
   [citena.anchor :as anchor]
   [citena.cli-scope :as cli-scope]
   [citena.drift :as drift]
   [citena.hash :as hash]
   [citena.html :as html]
   [citena.markdown :as markdown]
   [citena.markdown.commonmark :as commonmark]
   [citena.policy :as policy]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.utf8 :as utf8]
   [clojure.string :as string]
   [medley.core :as medley])
  (:import
   (java.nio.charset StandardCharsets)))

(def ^:private default-preview-chars 160)
(def ^:private default-max-auto-border-steps 128)
(def ^:private valid-modes #{:cite :transclude :diverge :absence})
(def ^:private valid-match-modes #{:raw_markdown :rendered_text})
(def ^:private absence-forbidden-statuses #{:verified :unverified})

(defn- decode-container
  [container]
  (when (map? container)
    (let [decoded (schema/decode :citena/Container container)]
      (cond-> decoded
        (sequential? (:exclude decoded)) (update :exclude vec)
        (sequential? (:heading_path decoded)) (update :heading_path vec)))))

(defn- decode-output-scope
  [scope]
  (when (map? scope)
    (schema/decode :citena/OutputScope scope)))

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
  (if-not (:valid? occ)
    {:occurrence (:occurrence occ)
     :valid false
     :address (:address occ)
     :byte_start (:byte-start occ)
     :byte_end (:byte-end occ)
     :error (:error occ)}
    (let [scrub-res (if (seq ignore-spans)
                      (policy/scrub-volatile-spans (:rendered-text occ) ignore-spans scrub-opts)
                      (result/ok {:text (:rendered-text occ) :rule-counts []}))]
      (if (result/err? scrub-res)
        {:occurrence (:occurrence occ)
         :valid false
         :address (:address occ)
         :byte_start (:byte-start occ)
         :byte_end (:byte-end occ)
         :error (first (:errors scrub-res))}
        (let [{:keys [text rule-counts]} (:value scrub-res)
              raw-b (if (seq ignore-spans)
                      (.getBytes ^String text StandardCharsets/UTF_8)
                      (:raw-bytes occ))]
          (cond-> {:occurrence (:occurrence occ)
                   :valid true
                   :address (:address occ)
                   :byte_start (:byte-start occ)
                   :byte_end (:byte-end occ)
                   :exclude_counts (:exclude-counts occ)
                   :rendered_text text
                   :container_exact_sha256 (hash/sha256-bytes raw-b)
                   :container_norm_sha256 (hash/container-norm-sha256 :html_element text)}
            (seq rule-counts) (assoc :ignore_span_counts rule-counts)))))))

(defn- resolve-pin-policy-context
  [source-id check-policy opts]
  (let [catalog (:sources-catalog opts)
        sources-map (or (:sources catalog) (:sources opts))
        catalog-profiles (or (:profiles catalog) (:profiles opts))
        base-profiles (:base-profiles opts)
        max-span-chars (:max-ignore-span-chars opts)
        pol-opts (when (some? max-span-chars)
                   {:max-ignore-span-chars max-span-chars})
        has-catalog? (some? sources-map)]
    (cond
      has-catalog?
      (if-not (and (string? source-id) (pos? (count source-id)))
        (result/err :pin/missing-source-id
                    "Policy resolution with --sources requires a non-empty :source_id"
                    [:source_id])
        (result/bind
         (policy/validate-profiles catalog-profiles base-profiles pol-opts)
         (fn [all-profiles]
           (if-let [entry (get sources-map source-id)]
             (result/map-ok
              (policy/resolve-effective-policy
               (medley/assoc-some {:all-profiles all-profiles
                                   :source-entry entry
                                   :citation (when (some? check-policy) {:check_policy check-policy})}
                                  :max-ignore-span-chars max-span-chars))
              (fn [effective-policy]
                {:sources-map sources-map
                 :catalog-profiles catalog-profiles
                 :base-profiles base-profiles
                 :all-profiles all-profiles
                 :source-entry entry
                 :effective-policy effective-policy}))
             (result/err :graph/dangling-source-id
                         (str "Unknown source_id in sources catalog: " source-id)
                         [:source_id])))))

      (some? check-policy)
      (result/bind
       (if (some? base-profiles)
         (policy/validate-profiles nil base-profiles pol-opts)
         (result/ok nil))
       (fn [_]
         (result/map-ok
          (policy/resolve-effective-policy
           (medley/assoc-some {:profiles catalog-profiles
                               :base-profiles base-profiles
                               :citation {:check_policy check-policy}}
                              :max-ignore-span-chars max-span-chars))
          (fn [effective-policy]
            {:sources-map nil
             :catalog-profiles catalog-profiles
             :base-profiles base-profiles
             :source-entry nil
             :effective-policy effective-policy}))))

      (some? base-profiles)
      (result/map-ok
       (policy/validate-profiles nil base-profiles pol-opts)
       (fn [_]
         {:sources-map nil
          :catalog-profiles nil
          :base-profiles base-profiles
          :source-entry nil
          :effective-policy nil}))

      :else
      (result/ok {:sources-map nil
                  :catalog-profiles nil
                  :base-profiles base-profiles
                  :source-entry nil
                  :effective-policy nil}))))

(defn inspect-source
  "Inspects offline UTF-8 `doc-input` (bytes or string) without mutating any
  files, supporting:
  - Markdown AST container listing (`:list-containers? true`) and single-container preview
  - Raw HTML `html_element` + `exclude` occurrence listing and minimal-kernel preview
  - `local_cli` `output_scope` projection preview
  - Whole-file preview with `file_sha256` and `snapshot_sha256` metadata
  - Optional `:sources-catalog` + `:source-id` volatility policy resolution."
  ([doc-input]
   (inspect-source doc-input {}))
  ([doc-input opts]
   (result/bind
    (resolve-pin-policy-context (or (:source-id opts) (:source_id opts))
                                (:check_policy opts)
                                opts)
    (fn [{:keys [source-entry effective-policy]}]
      (let [parser (or (:parser opts) (commonmark/parser))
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
            html-container? (and (map? eval-container) (= :html_element (:kind eval-container)))
            ignore-spans (:ignore_spans effective-policy)
            scrub-opts (when (some? (:max-ignore-span-chars opts))
                         {:max-ignore-span-chars (:max-ignore-span-chars opts)})
            raw-mm (:match_mode opts)
            match-mode (when (some? raw-mm) (schema/decode :citena/MatchMode raw-mm))
            html-opts (select-keys opts [:max-file-bytes :max-ast-nodes])]
        (cond
          (and (some? match-mode) (not (contains? valid-match-modes match-mode)))
          (result/err :anchor/invalid-match-mode
                      (str "Invalid match_mode (expected :raw_markdown or :rendered_text): " (pr-str raw-mm))
                      [:match_mode])

          (and html-container? (= :raw_markdown match-mode))
          (result/err :anchor/invalid-match-mode
                      "html_element containers require match_mode :rendered_text (raw_markdown is forbidden)"
                      [:match_mode])

          :else
          (result/bind
           (markdown/->utf8-bytes doc-input)
           (fn [^bytes raw-bytes]
             (let [file-sha (hash/sha256-bytes raw-bytes)
                   scope-res (if (some? output-scope)
                               (cli-scope/project-bytes raw-bytes output-scope)
                               (result/ok nil))]
               (result/bind
                scope-res
                (fn [scoped]
                  (let [^String scoped-text (:text scoped)
                        ^bytes effective-bytes (if (some? scoped-text)
                                                 (.getBytes scoped-text StandardCharsets/UTF_8)
                                                 raw-bytes)
                        base (cond-> {:file_sha256 file-sha
                                      :snapshot_sha256 file-sha
                                      :byte_length (alength raw-bytes)}
                               (some? output-scope) (assoc :output_scope output-scope
                                                           :projected_text scoped-text)
                               (some? effective-policy) (assoc :effective_policy effective-policy))]
                    (cond
                      html-container?
                      (if list-containers?
                        (result/map-ok
                         (html/inspect-containers effective-bytes eval-container html-opts)
                         (fn [{:keys [selector exclude match-count occurrences]}]
                           (merge base
                                  {:mode :html_element
                                   :selector selector
                                   :exclude exclude
                                   :effective_exclude exclude
                                   :match_count match-count
                                   :occurrences (mapv #(format-html-occurrence % ignore-spans scrub-opts) occurrences)})))
                        (result/bind
                         (html/resolve-container effective-bytes eval-container html-opts)
                         (fn [c]
                           (let [scrub-res (if (seq ignore-spans)
                                             (policy/scrub-volatile-spans (:rendered-text c) ignore-spans scrub-opts)
                                             (result/ok {:text (:rendered-text c) :rule-counts []}))]
                             (result/map-ok
                              scrub-res
                              (fn [{:keys [text rule-counts]}]
                                (let [raw-b (if (seq ignore-spans)
                                              (.getBytes ^String text StandardCharsets/UTF_8)
                                              (:raw-bytes c))]
                                  (cond-> (merge base
                                                 {:mode :html_element
                                                  :container (:address c)
                                                  :effective_exclude (vec (:exclude c))
                                                  :occurrence (:occurrence c)
                                                  :match_count (:match-count c)
                                                  :exclude_counts (:exclude-counts c)
                                                  :byte_start (:byte-start c)
                                                  :byte_end (:byte-end c)
                                                  :rendered_text text
                                                  :kernel_text text
                                                  :container_exact_sha256 (hash/sha256-bytes raw-b)
                                                  :container_norm_sha256 (hash/container-norm-sha256 :html_element text)})
                                    (seq rule-counts) (assoc :ignore_span_counts rule-counts)))))))))

                      (some? eval-container)
                      (result/bind
                       (markdown/parse-containers parser effective-bytes)
                       (fn [containers]
                         (if list-containers?
                           (let [filtered (filter-markdown-containers containers eval-container)]
                             (result/ok
                              (merge base
                                     {:mode :markdown_document
                                      :containers (mapv #(summarize-markdown-container % preview-chars) filtered)})))
                           (result/bind
                            (anchor/locate-container containers eval-container)
                            (fn [c]
                              (let [eff-mm (or match-mode :raw_markdown)
                                    raw-scrub-res (if (seq ignore-spans)
                                                    (policy/scrub-volatile-spans (:text c) ignore-spans scrub-opts)
                                                    (result/ok {:text (:text c) :rule-counts []}))]
                                (result/bind
                                 raw-scrub-res
                                 (fn [{scrubbed-raw :text raw-counts :rule-counts}]
                                   (let [rend-scrub-res (if (and (seq ignore-spans) (not (string/blank? (:rendered-text c))))
                                                          (policy/scrub-volatile-spans (:rendered-text c) ignore-spans scrub-opts)
                                                          (result/ok {:text (:rendered-text c) :rule-counts raw-counts}))]
                                     (result/map-ok
                                      rend-scrub-res
                                      (fn [{scrubbed-rend :text rend-counts :rule-counts}]
                                        (let [kernel (if (= :rendered_text eff-mm) scrubbed-rend scrubbed-raw)
                                              counts (if (= :rendered_text eff-mm) rend-counts raw-counts)
                                              raw-b (if (seq ignore-spans)
                                                      (.getBytes ^String scrubbed-raw StandardCharsets/UTF_8)
                                                      (:raw-bytes c))]
                                          (cond-> (merge base
                                                         {:mode :markdown_container
                                                          :container (:address c)
                                                          :match_mode eff-mm
                                                          :byte_start (:byte-start c)
                                                          :byte_end (:byte-end c)
                                                          :text scrubbed-raw
                                                          :rendered_text scrubbed-rend
                                                          :kernel_text kernel
                                                          :container_exact_sha256 (hash/sha256-bytes raw-b)
                                                          :container_norm_sha256 (hash/container-norm-sha256 (:kind c) scrubbed-raw)})
                                            (seq counts) (assoc :ignore_span_counts counts))))))))))))))

                      (some? output-scope)
                      (let [scrub-res (if (seq ignore-spans)
                                        (policy/scrub-volatile-spans scoped-text ignore-spans scrub-opts)
                                        (result/ok {:text scoped-text :rule-counts []}))]
                        (result/map-ok
                         scrub-res
                         (fn [{:keys [text rule-counts]}]
                           (cond-> (merge base
                                          {:mode :output_scope
                                           :projected_text text
                                           :kernel_text text
                                           :quote_sha256 (hash/sha256-string text)})
                             (seq rule-counts) (assoc :ignore_span_counts rule-counts)))))

                      list-containers?
                      (result/map-ok
                       (markdown/parse-containers parser effective-bytes)
                       (fn [containers]
                         (merge base
                                {:mode :markdown_document
                                 :containers (mapv #(summarize-markdown-container % preview-chars) containers)})))

                      :else
                      (let [eff-mm (or match-mode :raw_markdown)]
                        (result/bind
                         (markdown/decode-utf8 effective-bytes (select-keys opts [:max-file-bytes]))
                         (fn [decoded]
                           (result/map-ok
                            (if (= :rendered_text eff-mm)
                              (markdown/render-plain-text parser effective-bytes)
                              (result/ok decoded))
                            (fn [kernel]
                              (merge base
                                     {:mode :whole_file
                                      :match_mode eff-mm
                                      :text decoded
                                      :kernel_text kernel
                                      :quote_sha256 (hash/sha256-string kernel)})))))))))))))))))))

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
       (result/bind
        (anchor/find-span-matches target-text span-spec)
        (fn [{:keys [kind-label unbordered-count matches]}]
          (cond
            (empty? matches)
            (if (pos? unbordered-count)
              (result/err :anchor/border-mismatch
                          (str "Span " kind-label " existed but did not satisfy prefix/suffix borders")
                          [:span])
              (result/err :anchor/missing-span
                          (str "Span " kind-label " not found inside target text")
                          [:span]))

            (> occ (count matches))
            (result/err :anchor/missing-span
                        (str "Span occurrence " occ " out of range (found " (count matches) ")")
                        [:span :occurrence])

            (== 1 (count matches))
            (let [clean (dissoc span-spec :occurrence)]
              (result/ok (cond-> clean
                           (empty? (:prefix clean)) (dissoc :prefix)
                           (empty? (:suffix clean)) (dissoc :suffix))))

            :else
            (let [{m-start :start m-end :end} (nth matches (dec occ))
                  init-prefix (or (:prefix span-spec) "")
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
                          (recur (inc step) next-p next-s)))))))))))))))

(defn- resolve-target-text-for-pin
  [parser ^bytes raw-bytes output-scope container match-mode html-opts ignore-spans max-ignore-span-chars]
  (result/bind
   (anchor/resolve-container-level
    raw-bytes
    {:output_scope output-scope :container container}
    (medley/assoc-some (merge {:parser parser} html-opts)
                       :ignore-spans (when (seq ignore-spans) ignore-spans)
                       :max-ignore-span-chars max-ignore-span-chars))
   (fn [{:keys [effective-bytes container-node scoped-text]}]
     (result/map-ok
      (cond
        (some? container-node)
        (if (= :rendered_text match-mode)
          (result/ok (:rendered-text container-node))
          (result/ok (:text container-node)))

        (and (some? scoped-text) (= :raw_markdown match-mode))
        (result/ok scoped-text)

        (= :rendered_text match-mode)
        (markdown/render-plain-text parser effective-bytes)

        :else
        (markdown/decode-utf8 effective-bytes (select-keys html-opts [:max-file-bytes])))
      (fn [target-text]
        {:target-text target-text
         :container-node container-node
         :scoped-text scoped-text})))))

(defn- emitted-container-address
  [explicit-container? declared-container container-node effective-policy]
  (when (and explicit-container? (some? container-node))
    (if (and (some? effective-policy)
             (= :html_element (:kind container-node)))
      (cond-> {:kind :html_element
               :selector (:selector container-node)}
        (seq (:exclude declared-container)) (assoc :exclude (vec (:exclude declared-container)))
        (false? (:inherit_exclude declared-container)) (assoc :inherit_exclude false)
        (or (some? (:occurrence declared-container)) (> (:match-count container-node) 1))
        (assoc :occurrence (:occurrence container-node)))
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
   (if-not (map? spec)
     (result/err :pin/invalid-spec "Pin specification must be a map")
     (let [source-id (:source_id spec)]
       (if-not (and (string? source-id) (pos? (count source-id)))
         (result/err :pin/missing-source-id
                     "Citation pinning requires a non-empty :source_id"
                     [:source_id])
         (result/bind
          (resolve-pin-policy-context source-id (:check_policy spec) opts)
          (fn [{:keys [sources-map catalog-profiles base-profiles source-entry effective-policy]}]
            (let [parser (or (:parser opts) (commonmark/parser))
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
                  html-container? (and (map? eval-container) (= :html_element (:kind eval-container)))
                  raw-span (:span spec)
                  span (decode-span raw-span html-container?)
                  span-match-mode-only? (and (map? span) (empty? (dissoc span :match_mode)))
                  absence-whole-target? (and (= :absence mode)
                                             (nil? output-scope)
                                             (or (nil? span) span-match-mode-only?))
                  top-mm (when (some? (:match_mode spec)) (schema/decode :citena/MatchMode (:match_mode spec)))
                  effective-mm (or (:match_mode span)
                                   top-mm
                                   (if html-container? :rendered_text :raw_markdown))
                  auto-borders? (boolean (or (:auto-borders spec) (:auto_borders spec) (:auto-borders opts)))
                  html-opts (select-keys opts [:max-file-bytes :max-ast-nodes])
                  ignore-spans (:ignore_spans effective-policy)
                  max-ignore-span-chars (:max-ignore-span-chars opts)]
              (cond
                (not (contains? valid-modes mode))
                (result/err :pin/invalid-mode
                            (str "Citation mode must be one of :cite, :transclude, :diverge, :absence; got "
                                 (pr-str (:mode spec)))
                            [:mode])

                (and (= :absence mode) (contains? absence-forbidden-statuses v-status))
                (result/err :graph/invalid-absence-mode
                            (str "Citation with mode absence is invalid for verification_status " (name v-status))
                            [:mode])

                (and (or (some? span) (some? top-mm)) (not (contains? valid-match-modes effective-mm)))
                (result/err :anchor/invalid-match-mode
                            (str "Anchor :match_mode must be :raw_markdown or :rendered_text, got "
                                 (pr-str effective-mm))
                            [:span :match_mode])

                (and html-container? (or (some? span) (some? top-mm)) (not= :rendered_text effective-mm))
                (result/err :anchor/invalid-match-mode
                            "html_element containers require match_mode :rendered_text (raw_markdown is forbidden)"
                            [:span :match_mode])

                (and auto-borders? (or (nil? span) span-match-mode-only?))
                (result/err :pin/invalid-auto-borders
                            "auto-borders requires a :span selector with an explicit :occurrence"
                            [:span])

                (and auto-borders? (not (and (integer? (:occurrence span)) (pos? (:occurrence span)))))
                (result/err :pin/invalid-auto-borders
                            "auto-borders requires an explicit 1-based positive :occurrence"
                            [:span :occurrence])

                (and (nil? span) (nil? output-scope) (not= :absence mode))
                (result/err :anchor/invalid-span
                            "Citation pinning requires :span (exact or start/end) or :output_scope"
                            [:span])

                :else
                (result/bind
                 (markdown/->utf8-bytes doc-input)
                 (fn [^bytes raw-bytes]
                   (let [file-sha (hash/sha256-bytes raw-bytes)
                         prepared-span-res
                         (cond
                           absence-whole-target?
                           (result/bind
                            (resolve-target-text-for-pin parser raw-bytes nil eval-container effective-mm html-opts
                                                         ignore-spans max-ignore-span-chars)
                            (fn [{:keys [target-text]}]
                              (if (empty? target-text)
                                (result/err :anchor/invalid-span
                                            "Cannot pin mode: absence against empty target text"
                                            [:span])
                                (result/ok {:exact target-text
                                            :match_mode effective-mm}))))

                           auto-borders?
                           (result/bind
                            (resolve-target-text-for-pin parser raw-bytes output-scope eval-container effective-mm html-opts
                                                         ignore-spans max-ignore-span-chars)
                            (fn [{:keys [target-text]}]
                              (derive-auto-borders target-text span
                                                   (select-keys opts [:max-auto-border-steps]))))

                           :else
                           (result/ok span))]
                     (result/bind
                      prepared-span-res
                      (fn [final-span]
                        (let [policy-check-res
                              (if (some? effective-policy)
                                (policy/validate-citation-policy
                                 {:container declared-container
                                  :output_scope output-scope
                                  :span final-span
                                  :hashes {:file_sha256 file-sha}}
                                 effective-policy
                                 (when (some? max-ignore-span-chars)
                                   {:max-ignore-span-chars max-ignore-span-chars}))
                                (result/ok true))]
                          (result/bind
                           policy-check-res
                           (fn [_]
                             (let [anchor-res (anchor/resolve-anchor
                                               raw-bytes
                                               (medley/assoc-some {}
                                                                  :output_scope output-scope
                                                                  :container eval-container
                                                                  :span final-span)
                                               (medley/assoc-some (merge {:parser parser} html-opts)
                                                                  :ignore-spans (when (seq ignore-spans) ignore-spans)
                                                                  :max-ignore-span-chars max-ignore-span-chars))]
                               (result/bind
                                anchor-res
                                (fn [{:keys [quote match_mode target_text span_offsets occurrence hashes] :as resolved}]
                                  (let [container-node (:container resolved)
                                        emitted-container (emitted-container-address
                                                           explicit-container?
                                                           declared-container
                                                           container-node
                                                           effective-policy)
                                        normalized-check-policy (when (some? (:check_policy spec))
                                                                  (policy/normalize-policy-layer (:check_policy spec)))
                                        citation (medley/assoc-some {:source_id source-id
                                                                     :mode mode
                                                                     :hashes hashes}
                                                                    :verification_status v-status
                                                                    :path path
                                                                    :output_scope (when explicit-scope? output-scope)
                                                                    :container emitted-container
                                                                    :span final-span
                                                                    :check_policy normalized-check-policy
                                                                    :origin (some-> (:origin spec) (->> (schema/decode :citena/Origin)))
                                                                    :disposition (some-> (:disposition spec) (->> (schema/decode :citena/Disposition)))
                                                                    :reasons (when (seq (:reasons spec)) (:reasons spec))
                                                                    :traces_to (when (seq (:traces_to spec)) (vec (:traces_to spec)))
                                                                    :release_range (:release_range spec)
                                                                    :notes (:notes spec))]
                                    (result/bind
                                     (schema/validate :citena/Citation citation)
                                     (fn [valid-citation]
                                       (let [verify-sources (if (and (some? sources-map)
                                                                     (some? (get-in sources-map [source-id :witness :snapshot_sha256])))
                                                              (assoc-in sources-map [source-id :witness :snapshot_sha256] file-sha)
                                                              sources-map)
                                             drift-item (drift/evaluate-citation
                                                         valid-citation
                                                         verify-sources
                                                         (fn [_ _ _] raw-bytes)
                                                         (medley/assoc-some {:parser parser
                                                                             :strict? true
                                                                             :check-mode :full}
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
                                                   (= :html_element (:kind container-node))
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
                                                       []))))))))))))))))))))))))))
