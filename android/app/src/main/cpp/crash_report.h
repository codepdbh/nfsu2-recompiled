// What the game was doing when the process died, written to files/game.log so the launcher
// can put it in the text of a GitHub issue (most players cannot attach a ZIP). Android's
// own crash dump has only native frames, and is often gone from logcat by then.
// Include once, from guest_runtime.cpp.
#pragma once
#include "runtime_log.h"
#include <atomic>
#include <cerrno>
#include <csignal>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <dlfcn.h>
#include <fcntl.h>
#include <string>
#include <sys/uio.h>
#include <ucontext.h>
#include <unistd.h>

class CrashReport {
public:
    struct Registers { const uint32_t *eax,*ecx,*edx,*ebx,*esp,*ebp,*esi,*edi,*func; };

    // File activity, kept in fixed arrays the signal handler can read. Called under the
    // guest machine lock.
    void opened(uint32_t handle,const char* name,long long size){
        auto& file=files_[handle%fileSlots];file.handle=handle;file.size=size;copy(file.name,name);
    }
    void read(uint32_t handle,long long offset,uint32_t wanted,uint32_t got){
        auto& file=files_[handle%fileSlots];auto& entry=reads_[readCount_%readSlots];
        copy(entry.name,file.handle==handle?file.name:"?");entry.size=file.handle==handle?file.size:-1;
        entry.offset=offset;entry.wanted=wanted;entry.got=got;++readCount_;
    }
    void missing(const char* name){
        for(const auto& known:missing_)if(!std::strncmp(known,name,nameBytes-1))return;
        copy(missing_[missingCount_++%missingSlots],name);
    }

    void install(const char* tag,void* base,uint64_t size,const Registers& registers){
        tag_=tag;base_=reinterpret_cast<uintptr_t>(base);size_=size;registers_=registers;
        char command[256]={};
        if(FILE* input=std::fopen("/proc/self/cmdline","r")){std::fread(command,1,sizeof command-1,input);std::fclose(input);}
        if(const char* game=std::strstr(command,":game"))
            std::snprintf(path_,sizeof path_,"/data/data/%.*s/files/game.log",int(game-command),command);
        Dl_info info{};if(dladdr(reinterpret_cast<void*>(&CrashReport::handle),&info))library_=reinterpret_cast<uintptr_t>(info.dli_fbase);
        std::time_t now=std::time(nullptr);std::tm local{};localtime_r(&now,&local);offset_=local.tm_gmtoff;
        if(installed_.exchange(true))return;
        active_=this;
        struct sigaction action{};action.sa_sigaction=&CrashReport::handle;action.sa_flags=SA_SIGINFO|SA_ONSTACK;sigemptyset(&action.sa_mask);
        for(int signal:{SIGSEGV,SIGBUS,SIGABRT,SIGFPE,SIGILL,SIGTRAP})sigaction(signal,&action,&previous_[signal]);
    }

    // Also for a stop the runtime detects itself (GuestStop), through the normal log.
    void logFiles(){
        char line[lineBytes];
        for(unsigned i=0;i<readSlots;++i)if(describeRead(i,line,sizeof line))NFS_RUNTIME_LOG(ANDROID_LOG_WARN,tag_,"%s",line);
        if(describeMissing(line,sizeof line))NFS_RUNTIME_LOG(ANDROID_LOG_WARN,tag_,"%s",line);
    }

private:
    static constexpr unsigned fileSlots=64,readSlots=6,missingSlots=10;
    static constexpr size_t nameBytes=40,lineBytes=640;
    struct File {char name[nameBytes];uint32_t handle;long long size;};
    struct Read {char name[nameBytes];long long size,offset;uint32_t wanted,got;};
    File files_[fileSlots]{};Read reads_[readSlots]{};char missing_[missingSlots][nameBytes]{};
    unsigned readCount_=0,missingCount_=0;
    const char* tag_="NFS";uintptr_t base_=0,library_=0;uint64_t size_=0;Registers registers_{};
    char path_[256]{};long offset_=0;
    struct sigaction previous_[NSIG]{};
    std::atomic<bool> installed_{false},reported_{false};
    inline static CrashReport* active_=nullptr;

    static void copy(char (&target)[nameBytes],const char* source){std::strncpy(target,source,nameBytes-1);target[nameBytes-1]=0;}

    bool describeRead(unsigned index,char* line,size_t bytes)const{
        unsigned available=readCount_<readSlots?readCount_:readSlots;if(index>=available)return false;
        const auto& entry=reads_[(readCount_-available+index)%readSlots];
        std::snprintf(line,bytes,"Guest read: %s at %lld, %u of %u bytes, file size %lld",entry.name,entry.offset,entry.got,entry.wanted,entry.size);
        return true;
    }
    bool describeMissing(char* line,size_t bytes)const{
        if(!missingCount_)return false;
        int used=std::snprintf(line,bytes,"Guest missing files:");
        for(const auto& name:missing_)if(name[0]&&used>0&&size_t(used)<bytes)used+=std::snprintf(line+used,bytes-size_t(used)," %s",name);
        return true;
    }

    // Reads this process's memory without faulting on a bad address.
    static bool peek(uintptr_t address,void* target,size_t bytes){
        iovec local{target,bytes},remote{reinterpret_cast<void*>(address),bytes};
        return process_vm_readv(getpid(),&local,1,&remote,1,0)==ssize_t(bytes);
    }

    // The line layout of game_log.h. No localtime here: it takes a lock.
    void emit(int file,const char* text)const{
        timespec now{};clock_gettime(CLOCK_REALTIME,&now);
        long long local=static_cast<long long>(now.tv_sec)+offset_;long long days=local/86400;int seconds=int(local%86400);
        // Civil date from a day count (Howard Hinnant's algorithm, positive days only).
        long long z=days+719468,era=z/146097;unsigned doe=unsigned(z-era*146097),yoe=(doe-doe/1460+doe/36524-doe/146096)/365;
        unsigned doy=doe-(365*yoe+yoe/4-yoe/100),mp=(5*doy+2)/153,day=doy-(153*mp+2)/5+1,month=mp<10?mp+3:mp-9;
        char line[lineBytes+64];
        int length=std::snprintf(line,sizeof line,"%02u-%02u %02d:%02d:%02d.%03d F %s: %s\n",month,day,seconds/3600,seconds/60%60,seconds%60,int(now.tv_nsec/1000000),tag_,text);
        if(length>0)(void)!::write(file,line,size_t(length)<sizeof line?size_t(length):sizeof line-1);
    }

    void report(int signal,siginfo_t* info,void* context)const{
        int file=path_[0]?::open(path_,O_WRONLY|O_APPEND|O_CLOEXEC):-1;if(file<0)return;
        char line[lineBytes];uintptr_t fault=signal==SIGSEGV||signal==SIGBUS?reinterpret_cast<uintptr_t>(info->si_addr):0;
        const char* name=signal==SIGSEGV?"SIGSEGV":signal==SIGBUS?"SIGBUS":signal==SIGABRT?"SIGABRT":signal==SIGFPE?"SIGFPE":signal==SIGILL?"SIGILL":"SIGTRAP";
        char where[64]="";
        if(signal==SIGSEGV||signal==SIGBUS){
            if(fault>=base_&&fault-base_<size_)std::snprintf(where,sizeof where," at guest %08x",unsigned(fault-base_));
            else std::snprintf(where,sizeof where," at host %llx",static_cast<unsigned long long>(fault));
        }
        std::snprintf(line,sizeof line,"Guest crash: %s%s func=%08x tid=%d",name,where,*registers_.func,int(gettid()));emit(file,line);
        std::snprintf(line,sizeof line,"Guest registers: eax=%08x ebx=%08x ecx=%08x edx=%08x esi=%08x edi=%08x ebp=%08x esp=%08x",*registers_.eax,*registers_.ebx,
            *registers_.ecx,*registers_.edx,*registers_.esi,*registers_.edi,*registers_.ebp,*registers_.esp);emit(file,line);
        uint32_t stack[12];
        if(uint64_t(*registers_.esp)+sizeof stack<=size_&&peek(base_+*registers_.esp,stack,sizeof stack)){
            int used=std::snprintf(line,sizeof line,"Guest stack:");
            for(uint32_t value:stack)used+=std::snprintf(line+used,sizeof line-size_t(used)," %08x",value);
            emit(file,line);
        }
        uintptr_t frames[20];unsigned count=0;
        auto* machine=&static_cast<ucontext_t*>(context)->uc_mcontext;
#if defined(__aarch64__)
        frames[count++]=machine->pc;uintptr_t frame=machine->regs[29],link=machine->regs[30];
        uintptr_t record[2];bool first=true;
        while(count<20&&frame&&!(frame&7)&&peek(frame,record,sizeof record)){
            if(first&&record[1]!=link&&link)frames[count++]=link-4;
            first=false;if(count<20&&record[1])frames[count++]=record[1]-4;
            if(record[0]<=frame)break;
            frame=record[0];
        }
#elif defined(__arm__)
        frames[count++]=machine->arm_pc;frames[count++]=(machine->arm_lr&~uintptr_t(1))-2;
#endif
        // Offsets in our library, for symbolizing; other libraries show as "-".
        int used=std::snprintf(line,sizeof line,"Guest native frames:");
        for(unsigned i=0;i<count&&size_t(used)+12<sizeof line;++i){
            Dl_info info{};bool ours=dladdr(reinterpret_cast<void*>(frames[i]),&info)&&reinterpret_cast<uintptr_t>(info.dli_fbase)==library_;
            if(ours)used+=std::snprintf(line+used,sizeof line-size_t(used)," %llx",static_cast<unsigned long long>(frames[i]-library_));
            else{const char* base=info.dli_fname?std::strrchr(info.dli_fname,'/'):nullptr;
                used+=std::snprintf(line+used,sizeof line-size_t(used)," %.20s",base?base+1:"-");}
        }
        emit(file,line);
        for(unsigned i=0;i<readSlots;++i)if(describeRead(i,line,sizeof line))emit(file,line);
        if(describeMissing(line,sizeof line))emit(file,line);
        ::close(file);
    }

    static void handle(int signal,siginfo_t* info,void* context){
        int saved=errno;auto* self=active_;
        if(!self->reported_.exchange(true))self->report(signal,info,context);
        errno=saved;
        // On to Android's crash dump (or whoever handled the signal before).
        const auto& previous=self->previous_[signal];
        if(previous.sa_flags&SA_SIGINFO&&previous.sa_sigaction){previous.sa_sigaction(signal,info,context);return;}
        if(previous.sa_handler==SIG_IGN)return;
        if(previous.sa_handler!=SIG_DFL){previous.sa_handler(signal);return;}
        struct sigaction fallback{};fallback.sa_handler=SIG_DFL;sigaction(signal,&fallback,nullptr);
        if(info->si_code<=0)raise(signal);  // sent, not a fault: it would not happen again by itself
    }
};
