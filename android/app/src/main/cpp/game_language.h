// Copies of the games often lack the text of some languages, and the games do not check:
// they search an empty table or use an unfilled buffer as the file, and crash seconds after
// starting (MW 0x7F0F48, U2 0x6FB09F with MEMCARD/LOCALE_<language>.loc; U2 0x4FF9D0 with
// LANGUAGES/<language>.BIN). A missing language file becomes the same one in English, or
// in any language there is.
#pragma once
#include "runtime_log.h"
#include <algorithm>
#include <cctype>
#include <cstdint>
#include <cstring>
#include <filesystem>
#include <set>
#include <string>
#include <vector>
#include <sys/syscall.h>
#include <unistd.h>

inline std::string languageLower(std::string text){
    for(char& c:text)c=char(std::tolower(static_cast<unsigned char>(c)));return text;
}

// The part of a lowercase file name before and after its language, or false.
inline bool splitLanguage(const std::string& folder,const std::string& file,std::string& before,std::string& after){
    static const char* const known[]={"english","french","german","italian","spanish","dutch","swedish","danish","korean","chinese",
        "japanese","polish","finnish","russian","thai","czech","hungarian","greek","norwegian","portuguese","brazilian_portuguese",
        "simplified_chinese","traditional_chinese"};
    before=folder=="memcard"?"locale_":"";
    if((folder!="languages"&&folder!="memcard")||file.rfind(before,0)!=0)return false;
    size_t best=0;
    for(const char* name:known){size_t length=std::strlen(name);
        if(length>best&&file.compare(before.size(),length,name)==0){
            char next=before.size()+length<file.size()?file[before.size()+length]:0;
            if(next=='.'||next=='_')best=length;}}
    if(!best)return false;
    after=file.substr(before.size()+best);return true;
}

inline std::filesystem::path fileInOtherLanguage(const std::filesystem::path& missing,const char* tag){
    const auto folder=languageLower(missing.parent_path().filename().string()),file=languageLower(missing.filename().string());
    std::string before,after;if(!splitLanguage(folder,file,before,after))return missing;
    std::filesystem::path chosen;std::string chosenName;std::error_code error;
    for(auto& entry:std::filesystem::directory_iterator(missing.parent_path(),error)){
        auto name=languageLower(entry.path().filename().string());std::string otherBefore,otherAfter;
        if(!splitLanguage(folder,name,otherBefore,otherAfter)||otherAfter!=after)continue;
        if(name==before+"english"+after){chosen=entry.path();break;}
        if(chosen.empty()||name<chosenName){chosen=entry.path();chosenName=name;}
    }
    static std::set<std::string> logged;
    if(logged.insert(file).second)NFS_RUNTIME_LOG(ANDROID_LOG_WARN,tag,"Language file %s/%s missing: %s",folder.c_str(),file.c_str(),
        chosen.empty()?"no other language in the folder":("using "+chosen.filename().string()).c_str());
    return chosen.empty()?missing:chosen;
}

// LOCALE_*.loc with no other language to take: a table of empty texts. Layout (little
// endian): "LOCH", header size, flags (bit 0: an id index follows), u16 language count,
// u16 current language, offset of each language; then "LOCL", size, 0, text count and the
// offset of each text. Must fit the 1 KB buffer the games read it into.
inline std::vector<uint8_t> emptyLocale(){
    constexpr uint32_t texts=128,header=0x14,table=0x10+texts*4,total=header+table+4;
    std::vector<uint8_t> data(total);
    auto put=[&](uint32_t at,uint32_t value){for(int i=0;i<4;++i)data[at+i]=uint8_t(value>>(8*i));};
    std::memcpy(&data[0],"LOCH",4);put(4,header);put(8,0);put(12,1);put(16,header);
    std::memcpy(&data[header],"LOCL",4);put(header+4,table+4);put(header+8,0);put(header+12,texts);
    for(uint32_t i=0;i<texts;++i)put(header+16+4*i,table);
    return data;
}
inline bool isLocaleFile(const std::filesystem::path& path){
    auto name=languageLower(path.filename().string());
    return languageLower(path.parent_path().filename().string())=="memcard"&&name.rfind("locale_",0)==0&&name.size()>4&&name.compare(name.size()-4,4,".loc")==0;
}
inline int openEmptyLocale(){
    int file=int(syscall(__NR_memfd_create,"locale.loc",1u /* MFD_CLOEXEC */));if(file<0)return -1;
    auto data=emptyLocale();
    if(::write(file,data.data(),data.size())!=ssize_t(data.size())||::lseek(file,0,SEEK_SET)!=0){::close(file);return -1;}
    return file;
}
