(ns citena.defaults
  "Loads shipped defaults from `resources/citena/defaults.yaml` and merges
  sparse caller or project overrides."
  (:require
   [citena.result :as result]
   [citena.yaml :as yaml]
   [clojure.java.io :as io]))

(def ^:private defaults-resource "citena/defaults.yaml")

(defn deep-merge
  "Recursively merges maps while replacing non-map values (including vectors)
  whole."
  [base override]
  (if (and (map? base) (map? override))
    (reduce-kv (fn [acc k v]
                 (assoc acc k (if (contains? acc k)
                                (deep-merge (get acc k) v)
                                v)))
               base
               override)
    override))

(defn load-defaults
  "Reads and parses `resources/citena/defaults.yaml` into a `citena.result`."
  []
  (if-let [url (io/resource defaults-resource)]
    (yaml/parse-string (slurp url :encoding "UTF-8") {:key-fn keyword})
    (result/err :defaults/missing-resource
                (str "Missing shipped defaults resource: " defaults-resource))))

(def ^:private cached-defaults
  (delay (load-defaults)))

(defn shipped-defaults
  "Returns the parsed shipped defaults result envelope (cached per process)."
  []
  @cached-defaults)

(defn resolve-config
  "Merges sparse map `overrides` onto `base` (or shipped defaults when called
  with one argument), returning a `citena.result`."
  ([overrides]
   (result/bind (shipped-defaults) #(resolve-config % overrides)))
  ([base overrides]
   (cond
     (nil? overrides) (result/ok base)
     (not (map? overrides)) (result/err :defaults/invalid-override
                                        "Configuration overrides must be a map")
     :else (result/ok (deep-merge base overrides)))))

(defn section
  "Returns a top-level section map from shipped defaults, throwing if the
  bundled resource itself is invalid."
  [section-key]
  (let [res (shipped-defaults)]
    (if (result/ok? res)
      (get (:value res) section-key)
      (throw (ex-info "Invalid shipped defaults resource"
                      {:errors (:errors res)})))))
