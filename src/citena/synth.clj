(ns citena.synth
  "Offline Fixed-Output Derivation (FOD) verifier, RFC 8785 JCS hasher,
  `citena.privacy`-guarded planner, and pluggable runner seam for locked
  `synthesize` nodes."
  (:require
   [citena.drift :as drift]
   [citena.hash :as hash]
   [citena.privacy :as privacy]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.yaml :as yaml]
   [clojure.string :as string]
   [medley.core :as medley]))

(def synth-lock-schema-key
  "Root Malli schema key for `synth.lock.yaml`."
  :citena/SynthLock)

(defn empty-lock
  "Returns an empty validated `synth.lock.yaml` structure."
  []
  {:schema_version 1
   :entries (sorted-map)})

(defn- normalize-inputs
  [inputs]
  (mapv (fn [item]
          (if (map? item)
            {:id (str (or (:id item) (:node_id item) ""))
             :output (str (or (:output item) ""))}
            {:id "" :output (str item)}))
        (or inputs [])))

(defn compute-node-hashes
  "Computes canonical RFC 8785 JCS SHA-256 digests (`input_hash`,
  `prompt_hash`, `config_hash`) for a synthesis node descriptor holding
  `:node_id` (or `:id`), `:inputs`, `:prompt`, `:model`, and optional `:params`."
  [synth-node]
  (let [node-id (or (:node_id synth-node) (:id synth-node))
        ordered-inputs (normalize-inputs (:inputs synth-node))
        prompt (str (or (:prompt synth-node) ""))
        model (str (or (:model synth-node) ""))
        params (or (:params synth-node) {})]
    {:node_id node-id
     :input_hash (hash/sha256-canonical-json {:inputs ordered-inputs})
     :prompt_hash (hash/sha256-canonical-json {:prompt prompt})
     :config_hash (hash/sha256-canonical-json {:model model :params params})
     :inputs ordered-inputs
     :input_ids (vec (remove empty? (map :id ordered-inputs)))
     :prompt prompt
     :model model
     :params params
     :source_ids (vec (sort (distinct (or (:source_ids synth-node) []))))
     :witness_ids (vec (sort (distinct (or (:witness_ids synth-node) []))))}))

(defn- node-private?
  [synth-node sources witnesses]
  (let [sids (:source_ids synth-node)
        wids (:witness_ids synth-node)
        source-private? (some (fn [sid]
                                (let [entry (get sources sid)]
                                  (or (privacy/private-witness? entry)
                                      (privacy/private-witness? (:witness entry)))))
                              sids)
        witness-private? (some (fn [wid]
                                 (privacy/private-witness? (get witnesses wid)))
                               wids)]
    (boolean (or (:private synth-node)
                 (:copyrighted synth-node)
                 source-private?
                 witness-private?))))

(defn- classify-entry
  [computed entry]
  (if (nil? entry)
    {:status :missing_lock
     :stale_fields []}
    (let [output-ok? (= (:output_hash entry)
                        (hash/sha256-string (or (:output entry) "")))
          stale-fields (cond-> []
                         (not= (:input_hash entry) (:input_hash computed)) (conj :input_hash)
                         (not= (:prompt_hash entry) (:prompt_hash computed)) (conj :prompt_hash)
                         (not= (:config_hash entry) (:config_hash computed)) (conj :config_hash))
          status (cond
                   (not output-ok?) :corrupt_output
                   (not= (:input_hash entry) (:input_hash computed)) :stale_inputs
                   (not= (:prompt_hash entry) (:prompt_hash computed)) :stale_prompt
                   (not= (:config_hash entry) (:config_hash computed)) :stale_config
                   :else :fresh)]
      {:status status
       :stale_fields (cond-> stale-fields
                       (not output-ok?) (conj :output_hash))})))

(defn- normalize-lock
  [lock]
  (if (nil? lock)
    (result/ok (empty-lock))
    (schema/validate synth-lock-schema-key lock)))

(defn- summarize-statuses
  [results]
  (let [freqs (frequencies (map :status results))]
    {:total (count results)
     :fresh (get freqs :fresh 0)
     :stale_inputs (get freqs :stale_inputs 0)
     :stale_prompt (get freqs :stale_prompt 0)
     :stale_config (get freqs :stale_config 0)
     :missing_lock (get freqs :missing_lock 0)
     :corrupt_output (get freqs :corrupt_output 0)}))

(defn- inspect-nodes
  [synth-nodes entries sources witnesses]
  (mapv (fn [node]
          (let [computed (compute-node-hashes node)
                nid (:node_id computed)
                entry (get entries nid)
                {:keys [status stale_fields]} (classify-entry computed entry)
                priv? (or (true? (:redacted entry))
                          (node-private? node sources witnesses))]
            {:node_id nid
             :computed computed
             :entry entry
             :status status
             :stale_fields stale_fields
             :private? priv?}))
        (sort-by #(or (:node_id %) (:id %)) synth-nodes)))

(defn verify-lock
  "Verifies every synthesis node strictly offline against committed
  `synth.lock.yaml` entries (zero network calls).

  Returns a `citena.result` holding:
  - `:fresh` — true when every synthesis node is `:fresh`.
  - `:results` — deterministically ordered per-node verification records.
  - `:outputs` — map `{node-id locked-output}` containing ONLY `:fresh` nodes.
  - `:summary` — per-status count map."
  ([synth-nodes lock]
   (verify-lock synth-nodes lock {}))
  ([synth-nodes lock {:keys [sources witnesses show-private]
                      :or {sources {} witnesses {} show-private false}}]
   (result/map-ok
    (normalize-lock lock)
    (fn [valid-lock]
      (let [inspected (inspect-nodes synth-nodes (:entries valid-lock) sources witnesses)
            results (mapv (fn [{:keys [node_id computed entry status stale_fields private?]}]
                            (let [base (cond-> {:node_id node_id
                                                :status status
                                                :stale_fields stale_fields
                                                :input_hash (:input_hash computed)
                                                :prompt_hash (:prompt_hash computed)
                                                :config_hash (:config_hash computed)
                                                :model (:model computed)
                                                :redacted private?}
                                         (some? entry) (assoc :locked_input_hash (:input_hash entry)
                                                              :locked_prompt_hash (:prompt_hash entry)
                                                              :locked_config_hash (:config_hash entry)
                                                              :output_hash (:output_hash entry))
                                         (= :fresh status) (assoc :output (:output entry)))]
                              (privacy/redact-provenance base {:show-private show-private})))
                          inspected)
            outputs (into (sorted-map)
                          (keep (fn [r]
                                  (when (= :fresh (:status r))
                                    [(:node_id r) (:output r)])))
                          results)]
        {:fresh (every? #(= :fresh (:status %)) results)
         :results results
         :outputs outputs
         :summary (summarize-statuses results)})))))

(defn- format-inputs-text
  [ordered-inputs]
  (string/join "\n\n"
               (map (fn [{:keys [id output]}]
                      (if (empty? id)
                        output
                        (str "## " id "\n" output)))
                    ordered-inputs)))

(defn plan-synthesis
  "Computes an offline synthesis plan listing all non-`:fresh` nodes with
  unified input diffs (`java-diff-utils`), redacted via `citena.privacy` when
  referencing private or copyrighted witnesses unless `:show-private true`."
  ([synth-nodes lock]
   (plan-synthesis synth-nodes lock {}))
  ([synth-nodes lock {:keys [sources witnesses previous-inputs show-private]
                      :or {sources {} witnesses {} previous-inputs {} show-private false}}]
   (result/map-ok
    (normalize-lock lock)
    (fn [valid-lock]
      (let [inspected (inspect-nodes synth-nodes (:entries valid-lock) sources witnesses)
            items (into []
                        (keep (fn [{:keys [node_id computed status stale_fields private?]}]
                                (when (not= :fresh status)
                                  (let [prev-text (get previous-inputs node_id "")
                                        curr-text (format-inputs-text (:inputs computed))
                                        raw-diff (drift/unified-diff node_id prev-text curr-text)
                                        diff (if (and private? (not show-private))
                                               (privacy/redact-diff (assoc raw-diff :private true)
                                                                    {:show-private false})
                                               raw-diff)]
                                    {:node_id node_id
                                     :status status
                                     :stale_fields stale_fields
                                     :input_hash (:input_hash computed)
                                     :prompt_hash (:prompt_hash computed)
                                     :config_hash (:config_hash computed)
                                     :model (:model computed)
                                     :redacted private?
                                     :diff diff}))))
                        inspected)]
        {:up_to_date? (empty? items)
         :items items
         :summary (summarize-statuses inspected)})))))

(defn- build-lock-entry
  [computed output priv? show-private]
  (let [safe-params (privacy/redact-provenance (:params computed) {:show-private show-private})
        entry (medley/assoc-some {:node_id (:node_id computed)
                                  :input_hash (:input_hash computed)
                                  :prompt_hash (:prompt_hash computed)
                                  :config_hash (:config_hash computed)
                                  :output_hash (hash/sha256-string output)
                                  :output output}
                                 :model (when (seq (:model computed)) (:model computed))
                                 :params (when (seq safe-params) safe-params)
                                 :input_ids (when (seq (:input_ids computed)) (:input_ids computed))
                                 :witness_ids (when (seq (:witness_ids computed)) (:witness_ids computed))
                                 :source_ids (when (seq (:source_ids computed)) (:source_ids computed))
                                 :redacted (when priv? true))]
    (privacy/redact-provenance entry {:show-private show-private})))

(defn- invoke-runner
  [runner computed]
  (let [payload {:node-id (:node_id computed)
                 :inputs (:inputs computed)
                 :prompt (:prompt computed)
                 :model (:model computed)
                 :params (:params computed)}
        raw (runner payload)]
    (cond
      (string? raw) (result/ok raw)
      (and (map? raw) (contains? raw :ok))
      (if (result/ok? raw)
        (let [v (:value raw)]
          (cond
            (string? v) (result/ok v)
            (and (map? v) (string? (:output v))) (result/ok (:output v))
            :else (result/err :synth/invalid-runner-output
                              "Synthesis runner result value must be a string or {:output string}")))
        raw)
      (and (map? raw) (string? (:output raw))) (result/ok (:output raw))
      :else (result/err :synth/invalid-runner-output
                        "Synthesis runner must return a string, {:output string}, or citena.result"))))

(defn run-synthesis
  "Runs the injected `runner` adapter
  `(fn [{:keys [node-id inputs prompt model params]}] ...)` for every
  non-`:fresh` synthesis node (or all nodes when `:force? true`), returning a
  deterministic updated `synth.lock.yaml` map wrapped in `citena.result`."
  ([synth-nodes lock runner]
   (run-synthesis synth-nodes lock runner {}))
  ([synth-nodes lock runner {:keys [sources witnesses force? show-private]
                             :or {sources {} witnesses {} force? false show-private false}}]
   (if-not (ifn? runner)
     (result/err :synth/invalid-runner "Synthesis runner must be callable")
     (result/let-ok [valid-lock (normalize-lock lock)
                     :let [existing-entries (:entries valid-lock)
                           inspected (inspect-nodes synth-nodes existing-entries sources witnesses)]
                     outcomes (result/collect
                               (map (fn [{:keys [node_id computed entry status private?]}]
                                      (if (and (not force?) (= :fresh status))
                                        (result/ok {:node_id node_id
                                                    :action :reused
                                                    :entry (privacy/redact-provenance entry {:show-private show-private})})
                                        (result/map-ok
                                         (result/map-error-path (invoke-runner runner computed) [:nodes node_id])
                                         (fn [output]
                                           {:node_id node_id
                                            :action :updated
                                            :entry (build-lock-entry computed output private? show-private)}))))
                                    inspected))]
       (let [updated-entries (reduce (fn [acc {:keys [node_id entry]}]
                                       (assoc acc node_id entry))
                                     (into (sorted-map) existing-entries)
                                     outcomes)]
         (result/ok {:lock {:schema_version 1
                            :entries updated-entries}
                     :updated_ids (into [] (comp (filter #(= :updated (:action %))) (map :node_id)) outcomes)
                     :reused_ids (into [] (comp (filter #(= :reused (:action %))) (map :node_id)) outcomes)}))))))

(defn canonical-lock-yaml
  "Serializes a `synth.lock.yaml` map as deterministic key-sorted block-style
  YAML 1.2 with a trailing newline, wrapped in `citena.result`."
  [lock]
  (yaml/emit-string lock))