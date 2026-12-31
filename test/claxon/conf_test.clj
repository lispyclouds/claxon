(ns claxon.conf-test
  (:require
   [claxon.conf :as conf]
   [clojure.test :refer [deftest is testing]]))

(deftest defaults-does-not-create-executor
  (testing "connect creates the default executor lazily rather than conf/defaults"
    (is (nil? (:claxon/executor (conf/defaults))))))
