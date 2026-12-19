(ns citena.emit.provenance
  "Pure RFC 8785 JCS `PROVENANCE.json` emitter backed by
  `:citena/ProvenanceReport` in `citena.schema`, `citena.graph`, and
  `citena.privacy`."
  (:require
   [citena.defaults :as defaults]
   [citena.graph :as graph]
   [citena.hash :as hash]
   [citena.privacy :as privacy]
   [citena.schema :as schema]
   [clojure.string :as string]))

(def provenance-schema-key
  "Root Malli schema key for `PROVENANCE.json`."
  :citena/ProvenanceReport)

(defn- collect-witnesses
  [sources top-witnesses]
  (let [from-sources (into {}
                           (keep (fn [[_ entry]]
                                   (when-let [w (:witness entry)]
                                     [(:witness_id w) w])))
                           sources)]
    (merge from-sources top-witnesses)))

(defn- attach-citation-witness
  [citation sources]
  (if (and (map? citation) (nil? (:witness citation)))
    (if-let [entry (get sources (:source_id citation))]
      (cond-> citation
        (some? (:witness entry)) (assoc :witness (:witness entry)))
      citation)
    citation))

(defn- format-provenance-node
  [rec sources]
  (let [cits (mapv #(attach-citation-witness % sources) (or (:citations rec) []))
        base {:id (:id rec)
              :declared_disposition (or (:declared_disposition rec) :included)
              :disposition (or (:disposition rec) :included)
              :maintainer_reasons (vec (or (:maintainer_reasons rec) []))
              :agent_reasons (vec (or (:agent_reasons rec) []))
              :citation_reasons (vec (or (:citation_reasons rec) []))
              :non_included_citations (vec (or (:non_included_citations rec) []))
              :rejected_alternatives (vec (or (:rejected_alternatives rec) []))}]
    (cond-> base
      (some? (:kind rec)) (assoc :kind (name (:kind rec)))
      (some? (:classifier_reason rec)) (assoc :classifier_reason (:classifier_reason rec))
      (some? (:origin rec)) (assoc :origin (:origin rec))
      (some? (:verification_status rec)) (assoc :verification_status (:verification_status rec))
      (seq (:traces_to rec)) (assoc :traces_to (vec (:traces_to rec)))
      (seq (:witness_ids rec)) (assoc :witness_ids (vec (:witness_ids rec)))
      (seq cits) (assoc :citations cits)
      (true? (:collapsed rec)) (assoc :collapsed true)
      (true? (:omitted_by_renderer rec)) (assoc :omitted_by_renderer true))))

(defn- collect-trace-edges
  [records]
  (->> records
       (mapcat (fn [rec]
                 (let [from (:id rec)
                       node-targets (:traces_to rec)
                       cit-targets (mapcat :traces_to (:citations rec))]
                   (map (fn [to] {:from from :to to})
                        (concat node-targets cit-targets)))))
       distinct
       (sort-by (juxt :from :to))
       vec))

(defn- format-synth-entries
  [resolved-ctx]
  (let [raw (or (get-in resolved-ctx [:synth :results])
                (:synth_results resolved-ctx)
                (map (fn [sn]
                       {:node_id (or (:node_id sn) (:id sn))
                        :status :missing-lock
                        :model (:model sn)})
                     (:synth_nodes resolved-ctx)))]
    (->> raw
         (map (fn [entry]
                (cond-> {:node_id (or (:node_id entry) (:id entry))
                         :status (or (:status entry) :missing-lock)}
                  (some? (:input_hash entry)) (assoc :input_hash (:input_hash entry))
                  (some? (:prompt_hash entry)) (assoc :prompt_hash (:prompt_hash entry))
                  (some? (:config_hash entry)) (assoc :config_hash (:config_hash entry))
                  (some? (:output_hash entry)) (assoc :output_hash (:output_hash entry))
                  (and (string? (:model entry)) (pos? (count (:model entry))))
                  (assoc :model (:model entry))
                  (true? (:redacted entry)) (assoc :redacted true))))
         (sort-by :node_id)
         vec)))

(defn- format-ledger-entries
  [resolved-ctx]
  (->> (or (:ledgers resolved-ctx) [])
       (map (fn [l]
              (cond-> {:summary (select-keys (:summary l)
                                             [:total :confirmed :changed :inconclusive
                                              :expired :hash_drifted :hash_missing
                                              :release_triggered])}
                (some? (:ledger_id l)) (assoc :ledger_id (:ledger_id l))
                (some? (:as_of l)) (assoc :as_of (:as_of l)))))
       (sort-by #(or (:ledger_id %) ""))
       vec))

(defn- build-graph-map
  [works sources witnesses records]
  {:works works
   :sources sources
   :witnesses witnesses
   :nodes (into (sorted-map)
                (map (fn [rec]
                       [(:id rec)
                        (cond-> {:id (:id rec)
                                 :disposition (or (:disposition rec) :included)
                                 :citations (vec (or (:citations rec) []))}
                          (some? (:origin rec)) (assoc :origin (:origin rec))
                          (seq (:traces_to rec)) (assoc :traces_to (vec (:traces_to rec)))
                          (seq (:witness_ids rec)) (assoc :witness_ids (vec (:witness_ids rec)))
                          (seq (:rejected_alternatives rec))
                          (assoc :rejected_alternatives (vec (:rejected_alternatives rec))))]))
                records)})

(def ^:private free-text-keys
  #{:text :notes :option :title :description :message})

(defn- scrub-private-strings
  [data paths placeholder]
  (if (empty? paths)
    data
    (let [scrub-str (fn [s]
                      (reduce (fn [acc p] (string/replace acc p placeholder)) s paths))
          scrub (fn scrub [x]
                  (cond
                    (map? x)
                    (reduce-kv (fn [acc k v]
                                 (assoc acc k (if (and (string? v) (contains? free-text-keys k))
                                                (scrub-str v)
                                                (scrub v))))
                               (empty x)
                               x)

                    (vector? x) (mapv scrub x)
                    (sequential? x) (mapv scrub x)
                    :else x))]
      (scrub data))))

(defn build-report
  "Constructs a deterministic `:citena/ProvenanceReport` map from
  `resolved-ctx`, redacting all private witnesses and copyrighted excerpts via
  `citena.privacy/redact-provenance` unless `:show-private true`."
  ([resolved-ctx]
   (build-report resolved-ctx {}))
  ([resolved-ctx {:keys [show-private] :or {show-private false}}]
   (let [redact-opts {:show-private (true? show-private)}
         placeholder (:redacted_path_placeholder (defaults/section :privacy))
         works (into (sorted-map) (or (:works resolved-ctx) {}))
         sources (into (sorted-map) (or (:sources resolved-ctx) {}))
         top-witnesses (or (:witnesses resolved-ctx) {})
         witnesses (into (sorted-map) (collect-witnesses sources top-witnesses))
         records (sort-by :id (or (:records resolved-ctx) []))
         graph-map (build-graph-map works sources witnesses records)
         priv-paths (when-not show-private
                      (privacy/collect-private-paths sources witnesses records))
         report {:schema_version 1
                 :works works
                 :witnesses witnesses
                 :nodes (mapv #(format-provenance-node % sources) records)
                 :traces_to (collect-trace-edges records)
                 :author_clusters (graph/author-clusters graph-map redact-opts)
                 :first_party_frontier (graph/first-party-frontier graph-map redact-opts)
                 :synthesis (format-synth-entries resolved-ctx)
                 :ledgers (format-ledger-entries resolved-ctx)}
         redacted (privacy/redact-provenance report redact-opts)]
     (if show-private
       redacted
       (scrub-private-strings redacted priv-paths placeholder)))))

(defn validate-report
  "Validates a built provenance report against `:citena/ProvenanceReport`."
  [report]
  (schema/validate provenance-schema-key report))

(defn render
  "Renders `PROVENANCE.json` as canonical RFC 8785 JCS JSON with a trailing
  newline."
  ([resolved-ctx]
   (render resolved-ctx {}))
  ([resolved-ctx opts]
   (str (hash/canonical-json (build-report resolved-ctx opts)) "\n")))