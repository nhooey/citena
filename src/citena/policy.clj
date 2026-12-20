(ns citena.policy
  "Pure volatility profile and check-policy resolution, additive HTML DOM
  exclusion composition, extraction-policy equality, and Level 2 boundary
  validation.

  All baseline profiles are loaded from `resources/citena/defaults.yaml` via
  `citena.defaults` with zero hardcoded defaults in Clojure."
  (:require
   [citena.defaults :as defaults]
   [citena.result :as result]
   [citena.schema :as schema]
   [clojure.string :as string]))

(def volatile-sentinel
  "Fixed canonical visible sentinel substituted for bounded `ignore_spans`
  matches inside Level 2 text kernels."
  "[citena:volatile]")

(defn max-ignore-span-chars
  "Returns the effective hard upper bound on any single `ignore_spans` match,
  defaulting to `limits.max_ignore_span_chars` from `resources/citena/defaults.yaml`."
  ([]
   (max-ignore-span-chars nil))
  ([override]
   (long (or override (:max_ignore_span_chars (defaults/section :limits))))))

(defn- key->str
  [k]
  (cond
    (string? k) k
    (keyword? k) (name k)
    :else (str k)))

(defn- normalize-kw
  [v]
  (cond
    (keyword? v) v
    (string? v) (keyword v)
    :else v))

(defn- dedup-preserving-order
  [coll]
  (loop [xs coll
         seen #{}
         acc []]
    (if-let [x (first xs)]
      (if (contains? seen x)
        (recur (rest xs) seen acc)
        (recur (rest xs) (conj seen x) (conj acc x)))
      acc)))

(defn- normalize-ignore-span
  [span]
  (if-not (map? span)
    span
    (reduce-kv (fn [acc k v]
                 (assoc acc (if (string? k) (keyword k) k) v))
               {}
               span)))

(defn normalize-policy-layer
  "Normalizes a sparse `CheckPolicy` or `SourceProfile` map into canonical
  keyword-keyed form."
  [m]
  (when (map? m)
    (let [kw-map (reduce-kv (fn [acc k v]
                              (assoc acc (if (string? k) (keyword k) k) v))
                            {}
                            m)]
      (cond-> {}
        (contains? kw-map :extends)
        (assoc :extends (:extends kw-map))

        (and (contains? kw-map :outer_churn) (some? (:outer_churn kw-map)))
        (assoc :outer_churn (normalize-kw (:outer_churn kw-map)))

        (and (contains? kw-map :html_exclude) (some? (:html_exclude kw-map)))
        (assoc :html_exclude (vec (:html_exclude kw-map)))

        (and (contains? kw-map :html_exclude_extra) (some? (:html_exclude_extra kw-map)))
        (assoc :html_exclude_extra (vec (:html_exclude_extra kw-map)))

        (and (contains? kw-map :ignore_spans) (some? (:ignore_spans kw-map)))
        (assoc :ignore_spans (mapv normalize-ignore-span (:ignore_spans kw-map)))))))

(defn normalize-profile-map
  "Normalizes a map of profile names (string or keyword keys) to normalized
  profile definitions keyed by string profile names."
  [profiles]
  (if-not (map? profiles)
    {}
    (reduce-kv (fn [acc k v]
                 (assoc acc (key->str k) (normalize-policy-layer v)))
               {}
               profiles)))

(defn shipped-profiles
  "Returns the normalized baseline volatility profiles loaded from
  `resources/citena/defaults.yaml` under `drift.profiles`."
  []
  (normalize-profile-map (:profiles (defaults/section :drift))))

(defn combine-profiles
  "Merges catalog-local `catalog-profiles` over `base-profiles` (defaulting to
  `shipped-profiles`), returning a string-keyed map of normalized profiles."
  ([catalog-profiles]
   (combine-profiles nil catalog-profiles))
  ([base-profiles catalog-profiles]
   (merge (shipped-profiles)
          (normalize-profile-map base-profiles)
          (normalize-profile-map catalog-profiles))))

(defn- apply-policy-layer
  [acc layer]
  (if-not (map? layer)
    acc
    (let [with-outer (if (some? (:outer_churn layer))
                       (assoc acc :outer_churn (:outer_churn layer))
                       acc)
          with-replace (if (contains? layer :html_exclude)
                         (assoc with-outer :html_exclude (dedup-preserving-order (:html_exclude layer)))
                         with-outer)
          with-extra (if (seq (:html_exclude_extra layer))
                       (update with-replace :html_exclude #(dedup-preserving-order (concat % (:html_exclude_extra layer))))
                       with-replace)]
      (if (contains? layer :ignore_spans)
        (assoc with-extra :ignore_spans (vec (:ignore_spans layer)))
        with-extra))))

(defn- shipped-static-baseline
  []
  (apply-policy-layer {:html_exclude []} (get (shipped-profiles) "static-file")))

(defn- canonicalize-cycle
  "Rotates a cycle path `[a b c a]` to begin at its lexicographically smallest
  profile ID while preserving directed `extends` edge order."
  [cycle-path]
  (let [body (pop cycle-path)
        n (count body)
        min-idx (first (sort-by #(nth body %) (range n)))
        rotated (into (subvec body min-idx) (subvec body 0 min-idx))]
    (conj rotated (first rotated))))

(defn- find-profile-cycles
  "Deterministically detects directed cycles in profile `extends` chains
  (including self-`extends`) and returns a sorted vector of canonical cycle
  paths."
  [profiles]
  (let [sorted-ids (vec (sort (keys profiles)))]
    (loop [remaining sorted-ids
           visited #{}
           cycles #{}]
      (if-let [start-id (first remaining)]
        (if (contains? visited start-id)
          (recur (rest remaining) visited cycles)
          (let [[visited' cycles']
                (loop [cur start-id
                       stack []
                       on-stack {}
                       vis visited]
                  (cond
                    (contains? on-stack cur)
                    (let [raw-cycle (conj (subvec stack (get on-stack cur)) cur)
                          canon (canonicalize-cycle raw-cycle)]
                      [(into vis stack) (conj cycles canon)])

                    (contains? vis cur)
                    [(into vis stack) cycles]

                    :else
                    (let [parent (get-in profiles [cur :extends])
                          stack' (conj stack cur)
                          on-stack' (assoc on-stack cur (count stack))]
                      (if (and (string? parent) (contains? profiles parent))
                        (recur parent stack' on-stack' vis)
                        [(into vis stack') cycles]))))]
            (recur (rest remaining) visited' cycles')))
        (vec (sort cycles))))))

(defn- normalize-raw-policy-for-schema
  [raw]
  (if-not (map? raw)
    raw
    (reduce-kv (fn [acc k v]
                 (let [nk (if (string? k) (keyword k) k)]
                   (assoc acc nk
                          (cond
                            (and (= nk :outer_churn) (string? v)) (keyword v)
                            (and (= nk :ignore_spans) (vector? v)) (mapv normalize-ignore-span v)
                            :else v))))
               {}
               raw)))

(defn validate-ignore-spans-bounds
  "Validates that every rule in `ignore-spans` declaring `:max_chars` does not
  exceed `max-limit` (`limits.max_ignore_span_chars`), returning a vector of
  structured `:policy/ignore-span-max-chars-exceeded` errors."
  [ignore-spans max-limit base-path]
  (if-not (sequential? ignore-spans)
    []
    (let [cap (max-ignore-span-chars max-limit)]
      (into []
            (keep-indexed
             (fn [idx rule]
               (let [mc (when (map? rule) (:max_chars rule))]
                 (when (and (integer? mc) (> (long mc) cap))
                   (result/error :policy/ignore-span-max-chars-exceeded
                                 (str "ignore_spans[" idx "].max_chars (" mc
                                      ") exceeds limits.max_ignore_span_chars (" cap ")")
                                 (conj base-path idx :max_chars))))))
            ignore-spans))))

(defn- validate-profile-entries
  [profiles-map max-limit]
  (if-not (map? profiles-map)
    []
    (into []
          (mapcat (fn [pid]
                    (let [raw-prof (get profiles-map pid)
                          norm-prof (normalize-raw-policy-for-schema raw-prof)
                          res (schema/validate :citena/SourceProfile norm-prof)]
                      (if (result/err? res)
                        (:errors (result/map-error-path res [:profiles (key->str pid)]))
                        (validate-ignore-spans-bounds
                         (:ignore_spans (:value res))
                         max-limit
                         [:profiles (key->str pid) :ignore_spans])))))
          (sort-by key->str (keys profiles-map)))))

(defn validate-profiles
  "Validates catalog-local `catalog-profiles` and optional `base-profiles`
  (from `citena.yaml` `drift.profiles`) merged over `shipped-profiles`.

  Checks closed `:citena/SourceProfile` schema (including CSS subset rules on
  `html_exclude` and `html_exclude_extra` and `ignore_spans` `max_chars` bounds
  against `limits.max_ignore_span_chars`), unknown `extends` targets, and
  acyclic `extends` inheritance (including self-`extends`, reporting canonical
  cycle paths). Returns `{:ok true :value combined-profiles}` or structured
  errors."
  ([catalog-profiles]
   (validate-profiles catalog-profiles nil nil))
  ([catalog-profiles base-profiles]
   (validate-profiles catalog-profiles base-profiles nil))
  ([catalog-profiles base-profiles opts]
   (cond
     (and (some? catalog-profiles) (not (map? catalog-profiles)))
     (result/err :graph/invalid-profiles "profiles must be a map" [:profiles])

     (and (some? base-profiles) (not (map? base-profiles)))
     (result/err :graph/invalid-profiles "base profiles must be a map" [:profiles])

     :else
     (let [max-limit (max-ignore-span-chars (:max-ignore-span-chars opts))
           base-schema-errs (validate-profile-entries base-profiles max-limit)
           catalog-schema-errs (validate-profile-entries catalog-profiles max-limit)
           schema-errs (vec (concat base-schema-errs catalog-schema-errs))
           combined (combine-profiles base-profiles catalog-profiles)
           unknown-extends-errs
           (into []
                 (keep (fn [pid]
                         (let [parent (get-in combined [pid :extends])]
                           (when (and (some? parent) (not (contains? combined parent)))
                             (result/error :graph/unknown-profile
                                           (str "Profile " pid " extends unknown profile: " parent)
                                           [:profiles pid :extends])))))
                 (sort (keys combined)))
           cycle-errs
           (mapv (fn [cycle-path]
                   (assoc (result/error :graph/profile-cycle
                                        (str "Cycle detected in profile extends chain: "
                                             (string/join " -> " cycle-path))
                                        [:profiles (first cycle-path) :extends])
                          :cycle cycle-path))
                 (find-profile-cycles combined))
           all-errs (vec (concat schema-errs unknown-extends-errs cycle-errs))]
       (if (seq all-errs)
         (result/errors all-errs)
         (result/ok combined))))))

(defn- resolve-profile-from-seed
  [all-profiles seed profile-name error-path]
  (let [pname (key->str profile-name)]
    (if-not (contains? all-profiles pname)
      (result/err :graph/unknown-profile
                  (str "Unknown volatility profile: " pname)
                  error-path)
      (loop [cur pname
             stack []
             on-stack {}]
        (cond
          (contains? on-stack cur)
          (let [raw-cycle (conj (subvec stack (get on-stack cur)) cur)
                canon (canonicalize-cycle raw-cycle)]
            (result/errors
             [(assoc (result/error :graph/profile-cycle
                                   (str "Cycle detected in profile extends chain: "
                                        (string/join " -> " canon))
                                   error-path)
                     :cycle canon)]))

          :else
          (let [prof (get all-profiles cur)
                parent (:extends prof)
                stack' (conj stack cur)
                on-stack' (assoc on-stack cur (count stack))]
            (cond
              (nil? parent)
              (let [chain (reverse stack')
                    resolved (reduce (fn [acc id]
                                       (apply-policy-layer acc (get all-profiles id)))
                                     seed
                                     chain)]
                (result/ok resolved))

              (not (contains? all-profiles parent))
              (result/err :graph/unknown-profile
                          (str "Profile " cur " extends unknown profile: " parent)
                          error-path)

              :else
              (recur parent stack' on-stack'))))))))

(defn- resolve-baseline-policy
  [all-profiles]
  (let [shipped-base (shipped-static-baseline)]
    (if (contains? all-profiles "static-file")
      (resolve-profile-from-seed all-profiles shipped-base "static-file" [:profiles "static-file"])
      (result/ok shipped-base))))

(defn resolve-profile
  "Resolves `profile-name` across `all-profiles` by following its acyclic
  `extends` chain from root to leaf on top of the effective `static-file`
  baseline (always seeded from shipped `defaults.yaml` so `:outer_churn` is
  never `nil`)."
  ([all-profiles profile-name]
   (resolve-profile all-profiles profile-name [:profile]))
  ([all-profiles profile-name error-path]
   (let [pname (key->str profile-name)]
     (if (= "static-file" pname)
       (resolve-profile-from-seed all-profiles (shipped-static-baseline) pname error-path)
       (result/bind
        (resolve-baseline-policy all-profiles)
        (fn [base-policy]
          (resolve-profile-from-seed all-profiles base-policy pname error-path)))))))

(defn- validate-optional-policy
  [raw-policy error-path max-limit]
  (if (nil? raw-policy)
    (result/ok nil)
    (let [norm (normalize-raw-policy-for-schema raw-policy)
          res (schema/validate :citena/CheckPolicy norm)]
      (if (result/err? res)
        (result/map-error-path res error-path)
        (let [normalized (normalize-policy-layer (:value res))
              bound-errs (validate-ignore-spans-bounds
                          (:ignore_spans normalized)
                          max-limit
                          (conj error-path :ignore_spans))]
          (if (seq bound-errs)
            (result/errors bound-errs)
            (result/ok normalized)))))))

(defn resolve-effective-policy
  "Resolves the effective check policy for a citation against its `source-entry`
  and profile catalog in strict precedence order:
  `static-file` baseline -> acyclic `extends` profile chain ->
  `SourceEntry.check_policy` -> `Citation.check_policy`.

  Returns `{:ok true :value {:outer_churn :report|:suppress :html_exclude [...] ...}}`."
  [{:keys [all-profiles profiles base-profiles source-entry citation] :as opts}]
  (let [max-limit (max-ignore-span-chars (:max-ignore-span-chars opts))
        combined (or all-profiles (combine-profiles base-profiles profiles))
        profile-name (:profile source-entry)
        base-res (if (some? profile-name)
                   (resolve-profile combined profile-name [:profile])
                   (resolve-baseline-policy combined))]
    (result/bind
     base-res
     (fn [from-profile]
       (let [prof-bound-errs (validate-ignore-spans-bounds
                              (:ignore_spans from-profile)
                              max-limit
                              [:profile :ignore_spans])]
         (if (seq prof-bound-errs)
           (result/errors prof-bound-errs)
           (result/bind
            (validate-optional-policy (:check_policy source-entry) [:check_policy] max-limit)
            (fn [src-policy]
              (result/map-ok
               (validate-optional-policy (:check_policy citation) [:check_policy] max-limit)
               (fn [cit-policy]
                 (-> from-profile
                     (apply-policy-layer src-policy)
                     (apply-policy-layer cit-policy))))))))))))

(defn effective-container
  "Applies effective DOM `html_exclude` selectors to an `:html_element`
  container by unioning inherited policy exclusions with `container.exclude`
  (deduplicated preserving order: policy -> container) unless
  `container.inherit_exclude` is explicitly `false`.

  Returns non-HTML or `nil` containers unchanged."
  [container effective-policy]
  (if-not (and (map? container) (= :html_element (:kind container)))
    container
    (let [inherit? (not (false? (:inherit_exclude container)))
          policy-excludes (if inherit? (:html_exclude effective-policy) [])
          local-excludes (or (:exclude container) [])
          merged (dedup-preserving-order (concat policy-excludes local-excludes))]
      (if (seq merged)
        (assoc container :exclude merged)
        (dissoc container :exclude)))))

(defn extraction-policy
  "Returns the canonical subset of effective extraction rules that influence
  Level 2 and Level 3 digests (excluding reporting-only fields such as
  `:outer_churn`). Used by `citena.graph/overlay-citation` for inherited hash
  invalidation and by `citena.source_cache` for Level 2 container cache keys."
  [container effective-policy]
  (let [eff (effective-container container effective-policy)
        ignore-spans (:ignore_spans effective-policy)]
    (cond-> {}
      (and (map? eff) (= :html_element (:kind eff)))
      (assoc :html_exclude (vec (or (:exclude eff) [])))

      (seq ignore-spans)
      (assoc :ignore_spans (vec ignore-spans)))))

(defn hash-verified-level2-boundary?
  "Returns true when a resolved citation declares a hash-verified Level 2
  boundary whose exact content kernel is pinned in `:hashes`: either a
  structural `:container` (verified by `container_exact_sha256`) or a spanless
  `local_cli` `:output_scope` (verified in full by `quote_sha256`).

  An `:output_scope` paired with a sub-`:span` and no `:container` pins only
  the sub-span's `quote_sha256` without pinning the surrounding projection, so
  it is not a hash-verified Level 2 boundary."
  [{:keys [container output_scope span]}]
  (boolean (or (some? container)
               (and (some? output_scope) (nil? span)))))

(defn validate-citation-policy
  "Enforces fail-closed policy invariants on a resolved citation:
  - Any anchored citation (declaring `:span` or `:hashes`) whose effective
    `:outer_churn` is `:suppress` must declare a hash-verified Level 2 boundary
    (`:container`, or spanless `local_cli` `:output_scope`).
  - Any anchored citation whose effective policy declares `:ignore_spans` must
    declare a Level 2 `:container` or `local_cli` `:output_scope` extraction
    scope.
  - Every `ignore_spans` rule's `:max_chars` must not exceed
    `limits.max_ignore_span_chars`.
  Unanchored and snapshot-only witnesses (lacking both `:span` and `:hashes`)
  remain valid on volatile profiles."
  ([resolved-citation effective-policy]
   (validate-citation-policy resolved-citation effective-policy nil))
  ([resolved-citation effective-policy opts]
   (let [anchored? (or (some? (:span resolved-citation))
                       (some? (:hashes resolved-citation)))
         has-verified-level2? (hash-verified-level2-boundary? resolved-citation)
         has-level2-scope? (or (some? (:container resolved-citation))
                               (some? (:output_scope resolved-citation)))
         ignore-spans (:ignore_spans effective-policy)
         max-limit (max-ignore-span-chars (:max-ignore-span-chars opts))
         errs (cond-> []
                (and anchored?
                     (not has-verified-level2?)
                     (= :suppress (:outer_churn effective-policy)))
                (conj (result/error
                       :graph/suppress-requires-level2-boundary
                       "Anchored citations with outer_churn: suppress must declare a hash-verified Level 2 container or spanless output_scope (or override check_policy.outer_churn to report)"
                       [:check_policy :outer_churn]))

                (and anchored?
                     (not has-level2-scope?)
                     (seq ignore-spans))
                (conj (result/error
                       :graph/ignore-spans-requires-level2-boundary
                       "Anchored citations with ignore_spans must declare a Level 2 container or output_scope"
                       [:check_policy :ignore_spans]))

                (seq ignore-spans)
                (into (validate-ignore-spans-bounds ignore-spans max-limit [:check_policy :ignore_spans])))]
     (if (seq errs)
       (result/errors errs)
       (result/ok resolved-citation)))))

(defn- scrub-single-rule
  "Applies a single bounded literal `{:start :end}` rule strictly within single
  paragraphs (never crossing `\"\\n\\n\"` or `\"\\r\\n\\r\\n\"`) and strictly
  within `effective-max-chars` Unicode code points (inclusive of `start` and
  `end`) in guaranteed linear time."
  [^String text ^String start-tok ^String end-tok ^long effective-max-chars]
  (let [n (.length text)
        slen (.length start-tok)
        elen (.length end-tok)
        max-utf16 (* 2 effective-max-chars)
        sb (StringBuilder. n)]
    (loop [pos (int 0)
           matches (long 0)
           cached-end (int -2)
           cached-lf (int -2)
           cached-crlf (int -2)]
      (if (>= pos n)
        [(.toString sb) matches]
        (let [s-idx (.indexOf text start-tok pos)]
          (if (neg? s-idx)
            (do
              (.append sb text pos n)
              [(.toString sb) matches])
            (let [after-start (+ s-idx slen)
                  next-end (if (or (== cached-end -2)
                                   (and (>= cached-end 0) (< cached-end after-start)))
                             (.indexOf text end-tok after-start)
                             cached-end)]
              (if (neg? next-end)
                (do
                  (.append sb text pos n)
                  [(.toString sb) matches])
                (let [next-lf (if (or (== cached-lf -2)
                                      (and (>= cached-lf 0) (< cached-lf s-idx)))
                                (.indexOf text "\n\n" s-idx)
                                cached-lf)
                      next-crlf (if (or (== cached-crlf -2)
                                        (and (>= cached-crlf 0) (< cached-crlf s-idx)))
                                  (.indexOf text "\r\n\r\n" s-idx)
                                  cached-crlf)
                      para-limit (cond
                                   (and (>= next-lf 0) (>= next-crlf 0)) (min next-lf next-crlf)
                                   (>= next-lf 0) next-lf
                                   (>= next-crlf 0) next-crlf
                                   :else n)
                      match-end (+ next-end elen)
                      utf16-span (- match-end s-idx)
                      valid-match? (and (<= after-start para-limit)
                                        (<= match-end para-limit)
                                        (<= utf16-span max-utf16)
                                        (<= (.codePointCount text s-idx match-end)
                                            effective-max-chars))]
                  (if valid-match?
                    (do
                      (.append sb text pos s-idx)
                      (.append sb ^String volatile-sentinel)
                      (recur (int match-end) (inc matches) next-end next-lf next-crlf))
                    (do
                      (.append sb text pos after-start)
                      (recur (int after-start) matches next-end next-lf next-crlf))))))))))))

(defn scrub-volatile-spans
  "Deterministically scrubs bounded single-paragraph literal `ignore_spans`
  inside a Level 2 text kernel in declared rule order, replacing every valid
  match with `volatile-sentinel` (`\"[citena:volatile]\"`).

  Enforces:
  - Strictly regex-free linear-time literal matching.
  - Matches never cross `\"\\n\\n\"` (or `\"\\r\\n\\r\\n\"`) paragraph breaks.
  - Matches never exceed `effective_max_chars` Unicode code points (inclusive
    of `start` and `end`, defaulting to and capped by
    `limits.max_ignore_span_chars`).
  - Unclosed, over-limit, or cross-paragraph `start` occurrences remain
    untouched.
  - Fails closed with `:anchor/invalid-container` if scrubbing leaves an empty
    or whitespace-only semantic text kernel.

  Returns `{:ok true :value {:text scrubbed :rule-counts [{:start :end :max_chars :matches} ...]}}`."
  ([text ignore-spans]
   (scrub-volatile-spans text ignore-spans nil))
  ([text ignore-spans opts]
   (cond
     (not (string? text))
     (result/err :anchor/invalid-container
                 "Target text for ignore_spans scrubbing must be a string"
                 [:container])

     (empty? ignore-spans)
     (result/ok {:text text :rule-counts []})

     :else
     (let [max-limit (max-ignore-span-chars (:max-ignore-span-chars opts))
           norm-rules (mapv normalize-ignore-span ignore-spans)
           schema-errs (into []
                             (mapcat (fn [[idx rule]]
                                       (let [res (schema/validate :citena/IgnoreSpan rule)]
                                         (if (result/err? res)
                                           (:errors (result/map-error-path res [:check_policy :ignore_spans idx]))
                                           []))))
                             (map-indexed vector norm-rules))
           bound-errs (if (empty? schema-errs)
                        (validate-ignore-spans-bounds norm-rules max-limit [:check_policy :ignore_spans])
                        [])
           all-errs (vec (concat schema-errs bound-errs))]
       (if (seq all-errs)
         (result/errors all-errs)
         (let [[final-text rule-counts total-matches]
               (reduce (fn [[cur-text counts total] {:keys [start end max_chars]}]
                         (let [eff-max (long (or max_chars max-limit))
                               [next-text hit-count] (scrub-single-rule cur-text start end eff-max)]
                           [next-text
                            (conj counts {:start start
                                          :end end
                                          :max_chars eff-max
                                          :matches hit-count})
                            (+ total hit-count)]))
                       [text [] 0]
                       norm-rules)
               semantically-empty? (or (string/blank? final-text)
                                       (and (pos? total-matches)
                                            (string/blank? (string/replace final-text volatile-sentinel ""))))]
           (if semantically-empty?
             (result/err :anchor/invalid-container
                         "Applying ignore_spans produced an empty or whitespace-only text kernel"
                         [:container])
             (result/ok {:text final-text
                         :rule-counts rule-counts}))))))))
