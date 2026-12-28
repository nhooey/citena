(ns citena.emit.provenance
  "Pure deterministic `provenance.yaml` emitter backed by
  `:citena/ProvenanceReport` in `citena.schema`, `citena.graph`, and
  `citena.privacy`."
  (:require
   [citena.defaults :as defaults]
   [citena.graph :as graph]
   [citena.privacy :as privacy]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.yaml :as yaml]
   [medley.core :as medley]))

(def provenance-schema-key
  "Root Malli schema key for `provenance.yaml`."
  :citena/ProvenanceReport)

(defn- format-provenance-node
  [rec sources]
  (let [cits (mapv #(privacy/attach-source-witness % sources) (or (:citations rec) []))
        base {:id (:id rec)
              :declared_disposition (or (:declared_disposition rec) :included)
              :disposition (or (:disposition rec) :included)
              :maintainer_reasons (vec (or (:maintainer_reasons rec) []))
              :agent_reasons (vec (or (:agent_reasons rec) []))
              :citation_reasons (vec (or (:citation_reasons rec) []))
              :non_included_citations (vec (or (:non_included_citations rec) []))
              :rejected_alternatives (vec (or (:rejected_alternatives rec) []))}]
    (medley/assoc-some base
                       :kind (some-> (:kind rec) name)
                       :classifier_reason (:classifier_reason rec)
                       :origin (:origin rec)
                       :verification_status (:verification_status rec)
                       :traces_to (when (seq (:traces_to rec)) (vec (:traces_to rec)))
                       :witness_ids (when (seq (:witness_ids rec)) (vec (:witness_ids rec)))
                       :citations (when (seq cits) cits)
                       :collapsed (when (true? (:collapsed rec)) true)
                       :omitted_by_renderer (when (true? (:omitted_by_renderer rec)) true))))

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
                        :status :missing_lock
                        :model (:model sn)})
                     (:synth_nodes resolved-ctx)))]
    (->> raw
         (map (fn [entry]
                (medley/assoc-some {:node_id (or (:node_id entry) (:id entry))
                                    :status (or (:status entry) :missing_lock)}
                                   :input_hash (:input_hash entry)
                                   :prompt_hash (:prompt_hash entry)
                                   :config_hash (:config_hash entry)
                                   :output_hash (:output_hash entry)
                                   :model (when (and (string? (:model entry)) (pos? (count (:model entry))))
                                            (:model entry))
                                   :redacted (when (true? (:redacted entry)) true))))
         (sort-by :node_id)
         vec)))

(defn- format-ledger-entries
  [resolved-ctx]
  (->> (or (:ledgers resolved-ctx) [])
       (map (fn [l]
              (medley/assoc-some {:summary (select-keys (:summary l)
                                                        [:total :confirmed :changed :inconclusive
                                                         :expired :hash_drifted :hash_missing
                                                         :release_triggered])}
                                 :ledger_id (:ledger_id l)
                                 :as_of (:as_of l))))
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
                        (medley/assoc-some {:id (:id rec)
                                            :disposition (or (:disposition rec) :included)
                                            :citations (vec (or (:citations rec) []))}
                                           :origin (:origin rec)
                                           :traces_to (when (seq (:traces_to rec)) (vec (:traces_to rec)))
                                           :witness_ids (when (seq (:witness_ids rec)) (vec (:witness_ids rec)))
                                           :rejected_alternatives (when (seq (:rejected_alternatives rec))
                                                                    (vec (:rejected_alternatives rec))))]))
                records)})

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
         witnesses (into (sorted-map) (privacy/collect-witnesses sources top-witnesses))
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
       (privacy/scrub-private-strings redacted priv-paths placeholder)))))

(defn validate-report
  "Validates a built provenance report against `:citena/ProvenanceReport`."
  [report]
  (schema/validate provenance-schema-key report))

(defn render-report
  "Serializes a built provenance `report` map as deterministic key-sorted
  block-style UTF-8 YAML 1.2 with a trailing newline."
  [report]
  (let [res (yaml/emit-string report)]
    (if (result/ok? res)
      (:value res)
      (throw (ex-info "Failed to emit provenance.yaml" {:errors (:errors res)})))))

(defn render
  "Renders `provenance.yaml` as deterministic key-sorted block-style UTF-8 YAML
  1.2 with a trailing newline."
  ([resolved-ctx]
   (render resolved-ctx {}))
  ([resolved-ctx opts]
   (render-report (build-report resolved-ctx opts))))