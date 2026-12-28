/*
 * This is the source code of tgnet library v. 1.1
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2015-2018.
 */

#ifndef PROXYCHECKINFO_H
#define PROXYCHECKINFO_H

#include <algorithm>
#include <deque>
#include <sstream>
#include "Defines.h"

#ifdef ANDROID
#include <jni.h>
#endif

class ProxyCheckInfo {

public:
    ~ProxyCheckInfo();

    int32_t connectionNum = 0;
    int32_t requestToken = 0;
    std::string address;
    uint16_t port = 1080;
    std::string username;
    std::string password;
    std::string secret;
    int64_t pingId = 0;
    // One answer is not enough: some networks let the first packets of a connection through and then nothing (in Iran, measured
    // on 2026-12-28, a third of the proxies that answered once never answered again, and most others fell silent after some
    // forty packets). So a check asks more than one question on its connection, each in a packet of its own.
    int32_t questions = 1;
    int32_t timeout = 0;    // ms until the first answer; 0: as long as the connection waits
    int32_t asked = 0;
    int32_t answered = 0;
    int64_t ping = 0;       // how long the first answer took
    int64_t firstAnswerAt = 0;
    int64_t waitingSince = 0;
    int32_t mayWait = 0;            // so many questions may wait for their answers
    int64_t quickest = 0;           // the answer that took the least time
    std::deque<int64_t> askedAt;    // the further questions that wait
    // Gets what CheckAnswer.java reads: the ping, once every question is answered; -1 if none is; else the same below zero. With the ping
    // come the number of answers, and in the upper half how long the check went on after the first one.
    onRequestTimeFunc onRequestTime;

    int64_t passed(int64_t now) {
        return ping + ((int64_t) std::min(answered, 255) << 24) + ((now - firstAnswerAt) << 32);
    }

    int64_t failed(int64_t now) {
        return answered == 0 ? -1 : -1 - passed(now);
    }

    // It has not fallen silent, the proxy has closed the connection, as some do by themselves (REVIEW R255: 8 in 2,100 checks within the first
    // five answers). It works, then: this counts as five answers (CheckAnswer.QUESTIONS), and the connection as one that does not last.
    int64_t closed(int64_t now) {
        if (answered > 0) {
            answered = std::max(answered, 5);
        }
        return failed(now);
    }
    int32_t instanceNum = 0;

#ifdef ANDROID
    jobject ptr1 = nullptr;
#endif
};


#endif
