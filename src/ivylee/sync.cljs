(ns ivylee.sync
  "Optional remote reconcile over konserve-s3 (org.replikativ/konserve-s3 on
  Clojars). app-db + IndexedDB stay the source of truth (see ivylee.persist);
  this only folds a remote merge back in through the ordinary event funnel,
  never in the critical path of a user action. No settings UI yet — see
  ivylee.main/configure-remote! for the REPL/console entry point milestone 3's
  settings screen will eventually replace."
  (:require
    [clojure.core.async :refer [go <!]]
    [ivylee.app :as app]
    [ivylee.crdt :as crdt]
    [konserve-s3.core :refer [connect-s3-store]]
    [konserve.core :as k]))


(def remote-doc-key
  "Key under which the whole CRDT doc lives in the remote store, matching
  the local IndexedDB store's :doc key (see ivylee.persist)."
  :doc)


(def max-reconcile-attempts
  "Bound on retry-from-a-re-read-revision when another device's write lands
  between our read and our fenced write — see reconcile!."
  5)


(defn connect
  "Connect to (creating if absent) the configured remote store. `s3-spec` is
  konserve-s3.core/connect-s3-store's spec map (:endpoint :bucket :access-key
  :secret :id, plus optional :region/:path-style?/:session-token)."
  [s3-spec]
  (connect-s3-store s3-spec))


(defn- revision-mismatch?
  [err]
  (= :konserve/revision-mismatch (:type (ex-data err))))


(defn- reconcile-attempt!
  "One read-merge-fenced-write attempt against `remote-store`: read the
  remote doc together with its revision, merge `local-doc` into it, then
  write back conditioned on that same revision — the store's ETag If-Match
  closes the window between the read and the write. Yields the merged doc,
  ::conflict if the revision moved in between (the caller retries from a
  fresh read), or the underlying error.

  A doc written before konserve recorded revisions reads with a nil
  revision, which konserve refuses as :expected-revision. That one write
  goes out unconditionally instead — it mints the revision, so every later
  reconcile is fenced again."
  [remote-store local-doc]
  (go
    (let [read-result (<! (k/get remote-store remote-doc-key nil
                                 {:sync? false :with-revision? true}))]
      (if (instance? js/Error read-result)
        read-result
        (let [[remote-doc rev] read-result
              merged           (crdt/merge-docs remote-doc local-doc)
              write-opts       (cond-> {:sync? false}
                                 (some? rev) (assoc :expected-revision rev))
              write-result     (try
                                 (<! (k/assoc remote-store remote-doc-key merged write-opts))
                                 (catch :default e e))]
          (cond
            (and (instance? js/Error write-result) (revision-mismatch? write-result))
            ::conflict

            (instance? js/Error write-result)
            write-result

            :else merged))))))


(defn reconcile!
  "One push/pull cycle against an already-connected remote store (see
  reconcile-attempt!), retrying up to max-reconcile-attempts times on a
  revision conflict, then folds the result back into app-db via
  :remote/merged so the clock advances at its one stamping point.
  Dispatches :sync/start, then :sync/success or :sync/error; never throws."
  [system remote-store]
  (go
    (app/dispatch! system [:sync/start])
    (let [result (loop [attempt 0]
                   (let [local-doc (:doc @(:app-db system))
                         r         (<! (reconcile-attempt! remote-store local-doc))]
                     (cond
                       (not= ::conflict r) r

                       (< attempt max-reconcile-attempts) (recur (inc attempt))

                       :else
                       (ex-info "Reconcile gave up after repeated conflicting writes"
                                {:type :ivylee/reconcile-exhausted}))))]
      (tap> result)
      (if (instance? js/Error result)
        (app/dispatch! system [:sync/error {:error result}])
        (do (app/dispatch! system [:remote/merged {:doc result}])
            (app/dispatch! system [:sync/success])))
      nil)))
