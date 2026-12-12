(ns user
  "JVM REPL helpers for poking at the remote konserve store on R2 — the same
  store ivylee.sync reconciles against from the browser, read here through
  konserve-s3's JVM backend (both sides use Fressian, so the doc round-trips).

  Credentials come from the environment, never from this file:
    IVYLEE_R2_ACCOUNT     Cloudflare account id
    IVYLEE_R2_ACCESS_KEY  R2 API token access key
    IVYLEE_R2_SECRET      R2 API token secret
    IVYLEE_R2_BUCKET      (optional, default \"ivylee\")
    IVYLEE_R2_EU          (optional, default true — the bucket lives in the EU
                          jurisdiction; set to \"false\" for a default one)

  Start with `clj -M:dev:nrepl`, then see the comment block at the bottom."
  (:require
    [clojure.pprint :refer [pprint]]
    [konserve-s3.core]                  ; registers the :s3 backend
    [konserve.core :as k]
    [konserve.store :as store]))


(defn- env
  ([k] (env k nil))
  ([k default] (or (System/getenv k) default)))


(defn s3-spec
  "konserve-s3 JVM spec for the configured R2 bucket. Pass a store `id` (UUID
  or UUID string) to address one store; omit it for bucket-wide calls."
  ([] (s3-spec nil))
  ([id]
   (let [account (or (env "IVYLEE_R2_ACCOUNT")
                     (throw (ex-info "IVYLEE_R2_ACCOUNT is not set" {})))
         eu?     (not= "false" (env "IVYLEE_R2_EU" "true"))]
     (cond-> {:backend            :s3
              :bucket             (env "IVYLEE_R2_BUCKET" "ivylee")
              :region             "auto"
              :access-key         (env "IVYLEE_R2_ACCESS_KEY")
              :secret             (env "IVYLEE_R2_SECRET")
              :path-style-access? true
              :endpoint-override  {:protocol :https
                                   :hostname (str account (when eu? ".eu")
                                                  ".r2.cloudflarestorage.com")}}
       id (assoc :id (parse-uuid (str id)))))))


(defn stores
  "Set of store ids in the bucket (one per <id>_.konserve-metadata marker)."
  []
  (konserve-s3.core/list-stores (s3-spec)))


(defn connect
  "Connect to an existing store. Throws rather than creating one when `id` is
  wrong, so a typo can't leave an empty store behind in the bucket."
  [id]
  (store/connect-store (s3-spec id) {:sync? true}))


(defn store-keys
  "Key metadata of everything in `store`."
  [store]
  (k/keys store {:sync? true}))


(defn doc
  "The raw CRDT doc (registers with HLC stamps) under ivylee.sync's :doc key."
  [store]
  (k/get store :doc nil {:sync? true}))


(defn tasks
  "The doc's tasks with each LWW register collapsed to its value."
  [store]
  (update-vals (:tasks (doc store))
               (fn [task] (update-vals task :v))))


(defn summary
  "Per store in the bucket: how many tasks its doc holds. Handy for telling
  which of several stores is the one the devices actually sync to."
  []
  (into {}
        (for [id (stores)]
          [id (count (:tasks (doc (connect id))))])))


(comment
  (def my-stores (stores))
  (summary)

  (def store-id "0d157487-b76e-4e20-bfc9-4ea22f9cac60")

  (def s (connect (first (stores))))
  (store-keys s)
  (filter (fn [t]
            (and
              (false? (:deleted (second t)))
              (false? (:done? (second t)))))
          (tasks s))
  (pprint (doc s)))
