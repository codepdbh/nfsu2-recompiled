// Who runs guest code, and how the others wait for it.
//
// Guest registers are shared, so one guest thread runs at a time: the one that
// holds MachineMutex. Two things made the thread that draws lose time to it
// (U2 #3513, Snapdragon 8 Elite: 7 ms of a 30 ms frame spent getting it back):
//  - A blocked guest thread (event, mutex, timer, suspended) took the machine
//    every millisecond only to see that it still had to wait. Each visit could
//    cost the drawing thread a turn. Now it waits outside, on guestSignals, and
//    asks for the machine when what it waits for has happened.
//  - Every release woke all the queued threads. Now it wakes the next one.
// The drawing thread may also watch for its turn for a moment before sleeping,
// which saves the kernel's wake-up time. Only on phones with cores to spare, and
// for less and less time when it does not pay (setMachineSpin).
#pragma once
#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <mutex>
#include <thread>
#include <linux/futex.h>
#include <sys/syscall.h>
#include <unistd.h>

inline std::atomic<unsigned> machineSpinLimit{0};  // microseconds; 0 = never watch, sleep at once
inline thread_local bool watchesForMachine=false;  // the drawing thread only
inline void setMachineSpin(unsigned microseconds){machineSpinLimit.store(microseconds,std::memory_order_relaxed);}

// FIFO and recursive per thread, with the std::recursive_mutex interface. Fair on
// purpose: std::recursive_mutex let the game thread win again and again, and the
// guest audio thread filled its ring too late ("the sound loops").
class MachineMutex {
    enum : uint32_t {queued,granted,sleeping};
    struct Waiter {std::atomic<uint32_t> state{queued};std::thread::id thread;Waiter* next=nullptr;};
    std::mutex m_;
    Waiter *first_=nullptr,*last_=nullptr;
    std::atomic<unsigned> waiting_{0};
    std::thread::id owner_{};
    unsigned depth_=0;
    static void pause(){
#if defined(__aarch64__)||defined(__arm__)
        __asm__ __volatile__("yield");
#elif defined(__x86_64__)||defined(__i386__)
        __builtin_ia32_pause();
#endif
    }
    static bool watch(Waiter& me){
        const unsigned limit=watchesForMachine?machineSpinLimit.load(std::memory_order_relaxed):0;
        if(!limit)return false;
        thread_local unsigned budget=limit;
        budget=std::min(budget,limit);
        const auto until=std::chrono::steady_clock::now()+std::chrono::microseconds(budget);
        do{
            for(unsigned i=0;i<64;++i){if(me.state.load(std::memory_order_acquire)==granted){budget=std::min(budget*2,limit);return true;}pause();}
        }while(std::chrono::steady_clock::now()<until);
        budget=std::max(budget/2,std::min(limit,10u));
        return false;
    }
    static void waitTurn(Waiter& me){
        if(watch(me))return;
        uint32_t expected=queued;
        if(!me.state.compare_exchange_strong(expected,sleeping,std::memory_order_acq_rel))return;  // granted meanwhile
        while(me.state.load(std::memory_order_acquire)!=granted)
            syscall(SYS_futex,reinterpret_cast<uint32_t*>(&me.state),FUTEX_WAIT_PRIVATE,uint32_t(sleeping),nullptr,nullptr,0);
    }
public:
    // When the current owner got the machine, and how often it changed hands; only the owner touches them.
    std::chrono::steady_clock::time_point acquired{};
    uint64_t turns=0;
    void lock(){
        const auto me=std::this_thread::get_id();
        Waiter waiter;
        {
            std::lock_guard<std::mutex> l(m_);
            if(owner_==me){++depth_;return;}
            if(!depth_){owner_=me;depth_=1;++turns;acquired=std::chrono::steady_clock::now();return;}
            waiter.thread=me;
            (last_?last_->next:first_)=&waiter;last_=&waiter;
            waiting_.fetch_add(1,std::memory_order_relaxed);
        }
        waitTurn(waiter);
        ++turns;acquired=std::chrono::steady_clock::now();
    }
    bool try_lock(){
        const auto me=std::this_thread::get_id();
        std::lock_guard<std::mutex> l(m_);
        if(owner_==me){++depth_;return true;}
        if(depth_)return false;
        owner_=me;depth_=1;++turns;acquired=std::chrono::steady_clock::now();return true;
    }
    bool hasWaiters()const{return waiting_.load(std::memory_order_relaxed)!=0;}
    void unlock(){
        std::atomic<uint32_t>* state;uint32_t before;
        {
            std::lock_guard<std::mutex> l(m_);
            if(--depth_)return;
            Waiter* next=first_;
            if(!next){owner_={};return;}
            first_=next->next;if(!first_)last_=nullptr;
            waiting_.fetch_sub(1,std::memory_order_relaxed);
            owner_=next->thread;depth_=1;  // passed straight to the longest waiter
            state=&next->state;before=state->exchange(granted,std::memory_order_acq_rel);
        }
        // The waiter may be gone by now: only its address is used, and a wake-up nobody awaits is harmless.
        if(before==sleeping)syscall(SYS_futex,reinterpret_cast<uint32_t*>(state),FUTEX_WAKE_PRIVATE,1,nullptr,nullptr,0);
    }
};

// Where blocked guest threads wait without the machine. Change the (atomic) state, then call changed().
class GuestSignals {
    std::mutex m_;
    std::condition_variable cv_;
    std::atomic<unsigned> waiting_{0};
public:
    void changed(){
        if(!waiting_.load())return;
        {std::lock_guard<std::mutex> l(m_);}
        cv_.notify_all();
    }
    template<class Ready> void wait(std::chrono::steady_clock::time_point until,Ready ready){
        std::unique_lock<std::mutex> l(m_);
        ++waiting_;
        while(!ready()&&std::chrono::steady_clock::now()<until)cv_.wait_until(l,until);
        --waiting_;
    }
};
inline GuestSignals guestSignals;
