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
        (assoc :html_exclude_extra (vec (:html_exclude_extra kw-map)))))))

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
                         with-outer)]
      (if (seq (:html_exclude_extra layer))
        (update with-replace :html_exclude #(dedup-preserving-order (concat % (:html_exclude_extra layer))))
        with-replace))))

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

(defn- validate-profile-entries
  [profiles-map]
  (if-not (map? profiles-map)
    []
    (into []
          (mapcat (fn [pid]
                    (let [raw-prof (get profiles-map pid)
                          norm-prof (if (map? raw-prof)
                                      (reduce-kv (fn [acc k v]
                                                   (let [nk (if (string? k) (keyword k) k)]
                                                     (assoc acc nk (if (and (= nk :outer_churn) (string? v))
                                                                     (keyword v)
                                                                     v))))
                                                 {}
                                                 raw-prof)
                                      raw-prof)
                          res (schema/validate :citena/SourceProfile norm-prof)]
                      (if (result/err? res)
                        (:errors (result/map-error-path res [:profiles (key->str pid)]))
                        []))))
          (sort-by key->str (keys profiles-map)))))

(defn validate-profiles
  "Validates catalog-local `catalog-profiles` and optional `base-profiles`
  (from `citena.yaml` `drift.profiles`) merged over `shipped-profiles`.

  Checks closed `:citena/SourceProfile` schema (including CSS subset rules on
  `html_exclude` and `html_exclude_extra`), unknown `extends` targets, and
  acyclic `extends` inheritance (including self-`extends`, reporting canonical
  cycle paths). Returns `{:ok true :value combined-profiles}` or structured
  errors."
  ([catalog-profiles]
   (validate-profiles catalog-profiles nil))
  ([catalog-profiles base-profiles]
   (cond
     (and (some? catalog-profiles) (not (map? catalog-profiles)))
     (result/err :graph/invalid-profiles "profiles must be a map" [:profiles])

     (and (some? base-profiles) (not (map? base-profiles)))
     (result/err :graph/invalid-profiles "base profiles must be a map" [:profiles])

     :else
     (let [base-schema-errs (validate-profile-entries base-profiles)
           catalog-schema-errs (validate-profile-entries catalog-profiles)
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
  [raw-policy error-path]
  (if (nil? raw-policy)
    (result/ok nil)
    (let [norm (if (map? raw-policy)
                 (reduce-kv (fn [acc k v]
                              (let [nk (if (string? k) (keyword k) k)]
                                (assoc acc nk (if (and (= nk :outer_churn) (string? v))
                                                (keyword v)
                                                v))))
                            {}
                            raw-policy)
                 raw-policy)
          res (schema/validate :citena/CheckPolicy norm)]
      (if (result/err? res)
        (result/map-error-path res error-path)
        (result/ok (normalize-policy-layer (:value res)))))))

(defn resolve-effective-policy
  "Resolves the effective check policy for a citation against its `source-entry`
  and profile catalog in strict precedence order:
  `static-file` baseline -> acyclic `extends` profile chain ->
  `SourceEntry.check_policy` -> `Citation.check_policy`.

  Returns `{:ok true :value {:outer_churn :report|:suppress :html_exclude [...]}}`."
  [{:keys [all-profiles profiles base-profiles source-entry citation]}]
  (let [combined (or all-profiles (combine-profiles base-profiles profiles))
        profile-name (:profile source-entry)
        base-res (if (some? profile-name)
                   (resolve-profile combined profile-name [:profile])
                   (resolve-baseline-policy combined))]
    (result/bind
     base-res
     (fn [from-profile]
       (result/bind
        (validate-optional-policy (:check_policy source-entry) [:check_policy])
        (fn [src-policy]
          (result/map-ok
           (validate-optional-policy (:check_policy citation) [:check_policy])
           (fn [cit-policy]
             (-> from-profile
                 (apply-policy-layer src-policy)
                 (apply-policy-layer cit-policy))))))))))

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
  (let [eff (effective-container container effective-policy)]
    (cond-> {}
      (and (map? eff) (= :html_element (:kind eff)))
      (assoc :html_exclude (vec (or (:exclude eff) []))))))

(defn validate-citation-policy
  "Enforces fail-closed policy invariants on a resolved citation: any anchored
  citation (declaring `:span` or `:hashes`) whose effective `:outer_churn` is
  `:suppress` must declare a Level 2 `:container` or `local_cli`
  `:output_scope` boundary. Unanchored and snapshot-only witnesses (lacking both
  `:span` and `:hashes`) remain valid on volatile profiles."
  [resolved-citation effective-policy]
  (let [anchored? (or (some? (:span resolved-citation))
                      (some? (:hashes resolved-citation)))
        has-level2? (or (some? (:container resolved-citation))
                        (some? (:output_scope resolved-citation)))]
    (if (and anchored?
             (not has-level2?)
             (= :suppress (:outer_churn effective-policy)))
      (result/err :graph/suppress-requires-level2-boundary
                  "Anchored citations with outer_churn: suppress must declare a Level 2 container or output_scope (or override check_policy.outer_churn to report)"
                  [:check_policy :outer_churn])
      (result/ok resolved-citation))))
