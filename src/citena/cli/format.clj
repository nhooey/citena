(ns citena.cli.format
  "Pure, I/O-free formatting and rendering functions for `citena.cli`.

  Renders canonical JSON, deterministic YAML 1.2, human-readable summaries,
  aligned tables, and structured error diagnostics from pure Clojure data
  without filesystem or process access."
  (:require
   [citena.defaults :as defaults]
   [citena.hash :as hash]
   [citena.privacy :as privacy]
   [citena.result :as result]
   [citena.utf8 :as utf8]
   [citena.yaml :as yaml]
   [clojure.string :as string]))

(defn format-json
  "Formats `data` as a deterministic canonical JSON string with a trailing newline."
  [data]
  (str (hash/canonical-json data) "\n"))

(defn format-yaml
  "Formats `data` as deterministic key-sorted block-style YAML 1.2 with a
  trailing newline."
  [data]
  (let [res (yaml/emit-string data)]
    (if (result/ok? res)
      (:value res)
      (throw (ex-info "Failed to emit CLI YAML output" {:errors (:errors res)})))))

(defn render-formatted
  "Renders `data` according to CLI `--format` (`\"json\"`, `\"yaml\"`, or
  `\"human\"`), invoking `(human-fn)` only for `\"human\"`."
  [fmt data human-fn]
  (case fmt
    "json" (format-json data)
    "yaml" (format-yaml data)
    (human-fn)))

(defn format-error-code
  "Formats an error code keyword or value as `namespace/name` or string."
  [code]
  (cond
    (keyword? code) (if-let [ns-part (namespace code)]
                      (str ns-part "/" (name code))
                      (name code))
    (some? code) (str code)
    :else ""))

(defn format-candidate-line
  "Formats a single candidate span/container diagnostic line."
  [cand]
  (cond
    (contains? cand :start)
    (str "  occurrence " (:occurrence cand)
         " [" (:start cand) ".." (:end cand) "]:"
         " prefix=" (pr-str (:prefix cand))
         " quote=" (pr-str (:quote cand))
         " suffix=" (pr-str (:suffix cand)))

    (contains? cand :byte_start)
    (str "  occurrence " (:occurrence cand)
         " [bytes " (:byte_start cand) ".." (:byte_end cand) "]"
         (when (some? (:preview cand))
           (str ": " (pr-str (:preview cand)))))

    :else
    (str "  candidate " (pr-str cand))))

(defn format-error-output
  "Formats a sequence of structured `citena.result` error maps as `{:out :err}`
  for either `\"json\"` or human-readable output."
  [fmt errors]
  (if (= "json" fmt)
    {:out (format-json {:ok false :errors errors})
     :err ""}
    {:out ""
     :err (str (string/join "\n"
                            (map (fn [{:keys [code message path candidates]}]
                                   (str "error [" (format-error-code code) "]"
                                        (when (seq path) (str " " (string/join "." (map str path))))
                                        ": " message
                                        (when (seq candidates)
                                          (str "\n" (string/join "\n" (map format-candidate-line candidates))))))
                                 errors))
               "\n")}))

(defn format-drift-summary-line
  "Formats a single-line summary of drift counts."
  [s include-failed?]
  (let [sup-n (:suppressed_outer_churn s 0)]
    (str "drift: total=" (:total s 0)
         " fresh=" (:fresh s 0)
         " ambient_update=" (:ambient_update s 0)
         " context_drift=" (:context_drift s 0)
         " quote_drift=" (:quote_drift s 0)
         " unanchored=" (:unanchored s 0)
         (when include-failed? (str " failed=" (:failed s 0)))
         " watch-gaps=" (:watch_gaps s 0)
         (when (pos? sup-n) (str " (suppressed-outer=" sup-n ")"))
         "\n")))

(defn format-drift-item-line
  "Formats a single drift result item line."
  [item include-rejected-alert?]
  (str "  - " (:source_id item)
       (when-let [cid (:citation_id item)] (str " (" cid ")"))
       ": " (name (:status item))
       " [" (name (:reason item)) "]"
       (when (and include-rejected-alert? (:rejected_alert item)) " [REJECTED-ALERT]")
       "\n"))

(defn format-policy-finding-line
  "Formats a single policy finding line."
  [{:keys [severity code path message]}]
  (str "  - [" (name severity) "] " (format-error-code code)
       (when (seq path) (str " " (string/join "." (map #(if (keyword? %) (name %) (str %)) path))))
       ": " message "\n"))

(defn human-verify
  "Renders a human-readable `verify` report."
  [v show-suppressed?]
  (let [d-sum (get-in v [:drift :summary])
        suppressed-items (when (and show-suppressed? (not (:drift_skipped v)))
                           (filterv :outer_churn_suppressed (get-in v [:drift :results])))
        unused (:unused_witnesses v)
        findings (:policy_findings v)]
    (str (if (:passed v) "verify: OK" "verify: FAILED")
         " (strict=" (boolean (:strict v)) ")\n"
         (if (:drift_skipped v)
           (str "drift: skipped watch-gaps=" (:watch_gaps d-sum 0) "\n")
           (str (format-drift-summary-line d-sum false)
                (string/join "" (map #(format-drift-item-line % false) suppressed-items))))
         "ledgers: " (count (:ledgers v))
         (when (seq unused)
           (str "\nwarnings: " (count unused) " unused witness(es): "
                (string/join ", " (map :source_id unused))))
         (when (seq findings)
           (let [err-n (count (filter #(= :error (:severity %)) findings))
                 warn-n (count (filter #(= :warning (:severity %)) findings))
                 info-n (count (filter #(= :info (:severity %)) findings))]
             (str "\npolicy findings: " (count findings)
                  " (error=" err-n " warning=" warn-n " info=" info-n ")\n"
                  (string/trimr (string/join "" (map format-policy-finding-line findings))))))
         (when (seq (:failures v))
           (str "\nfailures: " (string/join ", " (map format-error-code (:failures v)))))
         "\n")))

(defn human-drift
  "Renders a human-readable `drift` report."
  [report show-suppressed?]
  (let [visible-items (if show-suppressed?
                        (:results report)
                        (remove :outer_churn_suppressed (:results report)))]
    (str (format-drift-summary-line (:summary report) true)
         (string/join "" (map #(format-drift-item-line % true) visible-items)))))

(defn human-recover
  "Renders a human-readable `recover` proposal report."
  [val]
  (let [props (:proposals val)]
    (if (empty? props)
      "recover: no drifted citations requiring recovery\n"
      (str "recover: " (count props) " proposal(s) (mutated=false)\n"
           (string/join
            ""
            (for [p props]
              (str "  - " (:source_id p)
                   (when-let [cid (:citation_id p)] (str " (" cid ")"))
                   ": " (count (:candidates p)) " candidate(s)\n")))))))

(defn human-build-write
  "Renders a human-readable `build` write summary."
  [wr]
  (str "build: wrote " (count (:written wr))
       ", unchanged " (count (:unchanged wr))
       " under " (or (:out wr) (:out-dir wr)) "\n"))

(def ^:private pair-quote-preview-max-chars 60)

(defn- single-line-cell
  [s]
  (let [cleaned (-> (or s "")
                    str
                    (string/replace #"[\r\n\t]+" " ")
                    (string/replace #" {2,}" " ")
                    string/trim)]
    (if (string/blank? cleaned) "-" cleaned)))

(defn- pair-target
  [pair path-placeholder show-private?]
  (let [w (:witness pair)
        private-redacted? (and (not show-private?)
                               (or (true? (:redacted pair))
                                   (true? (:redacted w))
                                   (privacy/private-witness? pair)
                                   (privacy/private-witness? w)))
        primary-target (or (:path pair)
                           (:path w)
                           (:presentation_url w))
        fallback-target (or (:url w) (:repo w))]
    (cond
      (some? primary-target) (single-line-cell primary-target)
      (some? fallback-target) (if private-redacted?
                                path-placeholder
                                (single-line-cell fallback-target))
      :else "-")))

(defn- pair-quote-preview
  [pair excerpt-placeholder]
  (let [span (or (:span pair) (get-in pair [:container :refinedBy]))
        start-exact (get-in span [:startSelector :exact])
        end-exact (get-in span [:endSelector :exact])
        raw-quote (cond
                    (some? (:exact span)) (:exact span)
                    (some? start-exact) (cond
                                          (and (= start-exact excerpt-placeholder)
                                               (= end-exact excerpt-placeholder))
                                          excerpt-placeholder

                                          (some? end-exact) (str start-exact " .. " end-exact)
                                          :else start-exact)
                    :else nil)
        cleaned (when (some? raw-quote)
                  (-> (str raw-quote)
                      (string/replace #"[\r\n\t]+" " ")
                      (string/replace #" {2,}" " ")
                      string/trim))]
    (if (string/blank? cleaned)
      "-"
      (utf8/surrogate-safe-preview cleaned pair-quote-preview-max-chars))))

(defn- pad-right
  [s width]
  (let [pad (- (int width) (count s))]
    (if (pos? pad)
      (str s (apply str (repeat pad \space)))
      s)))

(defn- format-table-row
  [cells widths]
  (let [last-idx (dec (count cells))]
    (string/join
     "  "
     (map-indexed (fn [idx cell]
                    (if (= idx last-idx)
                      cell
                      (pad-right cell (nth widths idx))))
                  cells))))

(defn format-aligned-table
  "Formats `headers` and `rows` as a space-padded, dash-separated text table."
  [headers rows]
  (let [all-rows (cons headers rows)
        col-count (count headers)
        widths (mapv (fn [idx]
                       (apply max (map #(count (nth % idx)) all-rows)))
                     (range col-count))
        sep-row (mapv #(apply str (repeat % \-)) widths)]
    (str (format-table-row headers widths) "\n"
         (string/join "  " sep-row) "\n"
         (string/join "" (map #(str (format-table-row % widths) "\n") rows)))))

(defn human-pairs
  "Renders claim-versus-pinned-source pairs as an aligned, redacted table."
  [v show-private?]
  (let [pairs (:pairs v)
        summary (str "pairs: " (count pairs) " claim-source pair(s)\n")]
    (if (empty? pairs)
      summary
      (let [privacy-cfg (defaults/section :privacy)
            path-placeholder (:redacted_path_placeholder privacy-cfg)
            excerpt-placeholder (:redacted_excerpt_placeholder privacy-cfg)
            rows (mapv (fn [pair]
                         (let [p (if show-private?
                                   pair
                                   (privacy/redact-provenance pair {:show-private false}))
                               claim-id (single-line-cell (or (:claim_id p) (:node_id p)))
                               source-id (single-line-cell (:source_id p))
                               mode-val (:mode p)
                               mode-str (single-line-cell (cond
                                                            (keyword? mode-val) (name mode-val)
                                                            (some? mode-val) (str mode-val)
                                                            :else nil))
                               target (pair-target p path-placeholder show-private?)
                               quote-str (pair-quote-preview p excerpt-placeholder)]
                           [claim-id source-id mode-str target quote-str]))
                       pairs)]
        (str summary
             (format-aligned-table ["claim_id" "source_id" "mode" "target" "quote"] rows))))))

(defn format-provenance
  "Renders a provenance query result for `query-kw` (`:report`, `:clusters`,
  `:frontier`, or `:blast-radius`) and format `fmt` (`\"json\"`, `\"yaml\"`,
  or `\"human\"`)."
  [query-kw fmt v]
  (if (= :report query-kw)
    (if (= "json" fmt)
      (format-json (:report v))
      (:yaml v))
    (if (= "json" fmt)
      (format-json v)
      (format-yaml v))))

(defn- format-ignore-span-counts
  [counts]
  (when (seq counts)
    (string/join ", "
                 (map #(str (pr-str (:start %)) ".." (pr-str (:end %))
                            "(max=" (:max_chars %) "):" (:matches %))
                      counts))))

(defn- format-exclude-counts
  [counts]
  (when (seq counts)
    (string/join ", "
                 (map #(str (:selector %) ":" (:matches %))
                      counts))))

(defn human-pin-inspect
  "Renders a human-readable `pin --list-containers` or `pin --preview` report."
  [insp]
  (let [mode (:mode insp)
        header (str "snapshot_sha256: " (:snapshot_sha256 insp) "\n"
                    (when-let [oc (get-in insp [:effective_policy :outer_churn])]
                      (str "effective_policy: outer_churn=" (name oc) "\n"))
                    (when (seq (:effective_exclude insp))
                      (str "effective_exclude: " (string/join ", " (:effective_exclude insp)) "\n"))
                    (when-let [isc (format-ignore-span-counts (:ignore_span_counts insp))]
                      (str "ignore_spans: " isc "\n"))
                    (when (:container_exact_sha256 insp)
                      (str "container_exact_sha256: " (:container_exact_sha256 insp) "\n"))
                    (when (:container_norm_sha256 insp)
                      (str "container_norm_sha256: " (:container_norm_sha256 insp) "\n"))
                    (when (:quote_sha256 insp)
                      (str "quote_sha256: " (:quote_sha256 insp) "\n")))]
    (case mode
      :markdown_document
      (str header
           "containers: " (count (:containers insp)) "\n"
           (string/join
            ""
            (for [c (:containers insp)]
              (str "  - " (name (:kind c))
                   (when (seq (:heading_path c))
                     (str " [" (string/join "/" (:heading_path c)) "]"))
                   (when (some? (:index c)) (str " #" (:index c)))
                   (when (some? (:lang c)) (str " (" (:lang c) ")"))
                   " bytes=" (:byte_start c) ".." (:byte_end c)
                   " preview=" (pr-str (:text_preview c))
                   "\n"))))

      :css
      (if (contains? insp :occurrences)
        (str header
             "selector: " (:value insp) " (matches=" (:match_count insp) ")\n"
             (string/join
              ""
              (for [occ (:occurrences insp)]
                (str "  - occurrence " (:occurrence occ)
                     " valid=" (:valid occ)
                     " bytes=" (:byte_start occ) ".." (:byte_end occ)
                     (when-let [ec (format-exclude-counts (:exclude_counts occ))]
                       (str " excludes=" ec))
                     (when-let [isc (format-ignore-span-counts (:ignore_span_counts occ))]
                       (str " ignore_spans=" isc))
                     "\n"
                     (if (:valid occ)
                       (str "    kernel: " (pr-str (:rendered_text occ)) "\n")
                       (str "    error: " (get-in occ [:error :message]) "\n"))))))
        (str header
             "selector: " (get-in insp [:container :value])
             " (occurrence=" (:occurrence insp) "/" (:match_count insp) ")\n"
             (when-let [ec (format-exclude-counts (:exclude_counts insp))]
               (str "excludes: " ec "\n"))
             "--- kernel ---\n"
             (:kernel_text insp)
             "\n"))

      (str header
           (when (:container insp)
             (str "container: " (pr-str (:container insp)) "\n"))
           (when (:output_scope insp)
             (str "output_scope: " (pr-str (:output_scope insp)) "\n"))
           "--- kernel ---\n"
           (:kernel_text insp)
           "\n"))))

(defn human-pin-result
  "Renders a human-readable `pin` result with kernel preview and emitted YAML citation."
  [pin-val yaml-str]
  (let [insp (:inspect pin-val)]
    (str "snapshot_sha256: " (:snapshot_sha256 pin-val) "\n"
         (when (:container_exact_sha256 insp)
           (str "container_exact_sha256: " (:container_exact_sha256 insp) "\n"))
         (when (:container_norm_sha256 insp)
           (str "container_norm_sha256: " (:container_norm_sha256 insp) "\n"))
         (when-let [ec (format-exclude-counts (:exclude_counts insp))]
           (str "excludes: " ec "\n"))
         (when-let [isc (format-ignore-span-counts (:ignore_span_counts insp))]
           (str "ignore_spans: " isc "\n"))
         "--- kernel ---\n"
         (:kernel_text insp) "\n"
         "--- citation ---\n"
         yaml-str)))

(defn human-capture-result
  "Renders a human-readable `snapshot capture` result."
  [cap yaml-str]
  (if (true? (:not_modified cap))
    (str "source_id: " (:source_id cap) "\n"
         "status: not_modified\n"
         "out_dir: " (:out_dir cap) "\n"
         "provider: " (get-in cap [:route :provider]) "\n"
         "presentation_url: " (get-in cap [:route :presentation_url]) "\n")
    (str "source_id: " (:source_id cap) "\n"
         "path: " (:path cap) "\n"
         "out_dir: " (:out_dir cap) "\n"
         "provider: " (get-in cap [:route :provider]) "\n"
         "presentation_url: " (get-in cap [:route :presentation_url]) "\n"
         "snapshot_sha256: " (:snapshot_sha256 cap) "\n"
         "--- source_entry ---\n"
         yaml-str)))

(defn human-snapshot-check
  "Renders a human-readable `snapshot check` report."
  [report]
  (str "snapshot check: " (name (:verdict report))
       " (should_update=" (boolean (:should_update report))
       ", raw_changed=" (boolean (:raw_changed report))
       ", kernel_changed=" (boolean (:kernel_changed report)) ")\n"
       "source: " (:source_id report)
       (when-let [p (:path report)] (str " (" p ")")) "\n"
       (when-let [a (:ancestry_status report)]
         (str "ancestry_status: " (name a) "\n"))
       (when-let [pr (:previous_rev report)]
         (str "previous_rev: " pr "\n"))
       (when-let [orv (:observed_rev report)]
         (str "observed_rev: " orv "\n"))
       "observed_file_sha256: " (:observed_file_sha256 report) "\n"
       (when-let [bf (:baseline_file_sha256 report)]
         (str "baseline_file_sha256: " bf "\n"))
       (when-let [ok (:observed_kernel_sha256 report)]
         (str "observed_kernel_sha256: " ok "\n"))
       (when-let [bk (:baseline_kernel_sha256 report)]
         (str "baseline_kernel_sha256: " bk "\n"))
       "citations: " (:citations_checked report) " checked, "
       (count (:affected_citation_ids report)) " affected\n"
       (when-let [msg (:message report)]
         (str "message: " msg "\n"))
       (string/join
        ""
        (for [item (:results report)]
          (str "  - " (or (:citation_id item) (:source_id item))
               ": " (name (:status item))
               " [" (name (:reason item)) "]\n")))))

(defn human-snapshot-fetch
  "Renders a human-readable `snapshot fetch` result."
  [res]
  (str "snapshot fetch: " (:source_id res)
       " (" (name (:action res)) ", mode=" (name (:mode res)) ")\n"
       (when-let [p (:path res)]
         (str "path: " p "\n"))
       "snapshots_dir: " (:snapshots_dir res) "\n"
       (when-let [sha (:sha256 res)]
         (str "sha256: " sha "\n"))
       (when-let [prev (:previous_sha256 res)]
         (str "previous_sha256: " prev "\n"))
       (when-let [up (:upstream_sha256 res)]
         (str "upstream_sha256: " up "\n"))))

(defn human-snapshot-refresh
  "Renders a human-readable `snapshot refresh` report."
  [report]
  (let [s (:summary report)
        not-mod (:not_modified s 0)]
    (str "snapshot refresh: total=" (:total s 0)
         " written=" (:written s 0)
         " unchanged=" (:unchanged s 0)
         " skipped=" (:skipped s 0)
         (when (pos? not-mod) (str " not_modified=" not-mod))
         "\n"
         (string/join
          ""
          (for [item (:results report)]
            (str "  - " (:source_id item)
                 (when-let [p (:path item)] (str " (" p ")"))
                 ": "
                 (name (:verdict item))
                 " -> " (name (:action item))
                 (when-let [sha (:sha256 item)] (str " [" sha "]"))
                 (when-let [up (:upstream_sha256 item)]
                   (str " upstream=" up))
                 (when-let [a (:ancestry_status item)]
                   (str " ancestry=" (name a)))
                 (when (or (:previous_rev item) (:observed_rev item))
                   (str " rev=" (or (:previous_rev item) "?")
                        ".." (or (:observed_rev item) "?")))
                 "\n"))))))

(defn human-route
  "Renders a human-readable `route` resolution result."
  [m]
  (str "route: " (:route_id m) " (layer=" (name (:layer m)) ")\n"
       "provider: " (:provider m)
       (when-let [wk (:witness_kind m)] (str " (witness_kind=" (name wk) ")")) "\n"
       "presentation_url: " (:presentation_url m) "\n"
       (when (true? (:redacted m))
         "redacted: true\n")
       (when (seq (:params m))
         (str "params:\n"
              (string/join "" (for [[k v] (sort-by key (:params m))]
                                (str "  " k ": " v "\n")))))
       (when (seq (:target m))
         (str "target:\n"
              (string/join "" (for [[k v] (sort-by key (:target m))]
                                (str "  " k ": " v "\n")))))))
