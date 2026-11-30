(ns schnaq.interface.utils.localstorage
  (:require [cljs.reader :as reader]
            [re-frame.core :as rf]))

;; Keys and values are stored as EDN strings (`pr-str`), the same format the
;; former hodgepodge dependency used, so existing entries stay readable.

(def ^:private local-storage
  ;; Accessing localStorage throws when the browser blocks storage.
  (try js/localStorage (catch :default _ nil)))

(def ^:private deserialize
  ;; Some views read on every render; parsing the same string twice is wasted work.
  (memoize reader/read-string))

(defn from-localstorage
  "Load specified key from localstorage, if localstorage is available."
  [key]
  (some-> local-storage (.getItem (pr-str key)) deserialize))

;; -----------------------------------------------------------------------------

(rf/reg-fx
 ;; Associates a value into local-storage. Can be retrieved as EDN via from-localstorage.
 :localstorage/assoc
 (fn [[key value]]
   (some-> local-storage (.setItem (pr-str key) (pr-str value)))))

(rf/reg-fx
 :localstorage/dissoc
 (fn [key]
   (some-> local-storage (.removeItem (pr-str key)))))
