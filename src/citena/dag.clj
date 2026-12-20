(ns citena.dag
  "Pure deterministic directed-graph cycle detection and canonical cycle rotation.")

(defn canonicalize-cycle
  "Rotates a cycle path `[a b c a]` (including self-loops `[a a]`) to begin at
  its lexicographically smallest node ID while preserving directed edge order."
  [cycle-path]
  (let [body (pop cycle-path)
        n (count body)
        min-idx (first (sort-by #(nth body %) (range n)))
        rotated (into (subvec body min-idx) (subvec body 0 min-idx))]
    (conj rotated (first rotated))))

(defn find-cycles
  "Deterministically detects directed cycles in `adj-map` (`node-id -> neighbors`),
  ignoring edges to nodes outside `adj-map` and returning a sorted vector of
  canonical rotated cycle paths (including self-loops `[a a]`)."
  [adj-map]
  (let [sorted-ids (vec (sort (keys adj-map)))
        adj (into {}
                  (map (fn [nid]
                         [nid (vec (sort (filter #(contains? adj-map %)
                                                 (get adj-map nid))))]))
                  sorted-ids)
        dfs (fn dfs [node stack on-stack visited cycles]
              (let [idx (count stack)
                    stack' (conj stack node)
                    on-stack' (assoc on-stack node idx)]
                (loop [neighbors (get adj node)
                       visited' visited
                       cycles' cycles]
                  (if-let [nxt (first neighbors)]
                    (cond
                      (contains? on-stack' nxt)
                      (let [raw-cycle (conj (subvec stack' (get on-stack' nxt)) nxt)
                            canon (canonicalize-cycle raw-cycle)]
                        (recur (rest neighbors) visited' (conj cycles' canon)))

                      (contains? visited' nxt)
                      (recur (rest neighbors) visited' cycles')

                      :else
                      (let [[v-next c-next] (dfs nxt stack' on-stack' visited' cycles')]
                        (recur (rest neighbors) v-next c-next)))
                    [(conj visited' node) cycles']))))]
    (loop [remaining sorted-ids
           visited #{}
           cycles #{}]
      (if-let [nid (first remaining)]
        (if (contains? visited nid)
          (recur (rest remaining) visited cycles)
          (let [[visited' cycles'] (dfs nid [] {} visited cycles)]
            (recur (rest remaining) visited' cycles')))
        (vec (sort cycles))))))
