// Mods: <game folder>/mods/<mod name>/ holds files laid out like the game folder
// (CARS/..., GLOBAL/..., FRONTEND/...). When the game reads a file, the copy in a
// mod is read instead; the game folder itself is never changed, so removing a mod
// folder, or turning mods off in the launcher, gives the original game back.
// Several mods may change the same file: the one whose folder name sorts last
// wins (01_base, 02_cars...). Game folders and files copied straight into mods/
// (mods/CARS/... without a mod folder) count as one mod that sorts first.
//
// Only data is replaced. The game's code is the lifted speed.exe, so .exe, .dll
// and .asi files (ASI loader plugins and the like) cannot run and are skipped;
// each is logged, and the launcher names them.
#pragma once
#include "runtime_log.h"
#include <algorithm>
#include <cctype>
#include <filesystem>
#include <set>
#include <string>
#include <system_error>
#include <unordered_map>
#include <vector>

class GameMods {
public:
    struct File {std::filesystem::path path;std::string mod;};

    // Indexes <root>/mods. Called once, when the game starts.
    void scan(const std::string& root,const char* tag){
        files_.clear();mods_.clear();
        if(!enabled_){NFS_RUNTIME_LOG(ANDROID_LOG_INFO,tag,"Mods: off in the launcher");return;}
        std::error_code error;std::filesystem::path folder=std::filesystem::path(root)/"mods";
        if(!std::filesystem::is_directory(folder,error)){NFS_RUNTIME_LOG(ANDROID_LOG_INFO,tag,"Mods: no mods folder");return;}
        // Top-level names of the game folder: a mods/ entry named like one of them is
        // a game folder copied straight into mods/, not a mod.
        std::set<std::string> gameNames;
        for(auto& entry:std::filesystem::directory_iterator(root,error))gameNames.insert(folded(entry.path().filename().string()));
        // mods/ itself: game folders and files copied straight into it, as one mod.
        std::vector<std::filesystem::path> modFolders,loose;
        for(auto& entry:std::filesystem::directory_iterator(folder,error)){
            auto name=folded(entry.path().filename().string());
            if(gameNames.count(name))loose.push_back(entry.path());
            else if(entry.is_directory(error))modFolders.push_back(entry.path());
        }
        std::sort(modFolders.begin(),modFolders.end(),[](auto& a,auto& b){return folded(a.filename().string())<folded(b.filename().string());});
        for(auto& entry:loose)add(entry,folder,"(mods)",tag);
        for(auto& mod:modFolders){auto base=modRoot(mod,gameNames);add(base,base,mod.filename().string(),tag);}
        std::string list;for(auto& [name,count]:mods_)list+=" "+name+" ("+std::to_string(count)+")";
        NFS_RUNTIME_LOG(ANDROID_LOG_INFO,tag,"Mods: %zu file(s) replaced or added from%s",files_.size(),list.empty()?" none":list.c_str());
    }
    void setEnabled(bool enabled){enabled_=enabled;}
    // The mod copy of a file, by its path relative to the game folder; null when no mod has it.
    const File* find(const std::filesystem::path& relative,const char* tag){
        if(files_.empty())return nullptr;
        std::string key;
        for(const auto& part:relative){if(part==".")continue;if(!key.empty())key+='/';key+=folded(part.string());}
        auto found=files_.find(key);
        if(found==files_.end())return nullptr;
        if(used_.insert(key).second&&used_.size()<=64)
            NFS_RUNTIME_LOG(ANDROID_LOG_INFO,tag,"Mod file %s from %s",key.c_str(),found->second.mod.c_str());
        return &found->second;
    }

private:
    static std::string folded(std::string text){
        std::transform(text.begin(),text.end(),text.begin(),[](unsigned char c){return char(std::tolower(c));});
        return text;
    }
    // Mods from PC often keep a wrapper folder (MyMod/Need for Speed Most Wanted/CARS/...):
    // the mod's root is the shallowest folder, up to three levels down, that holds
    // something named like the game folder's contents; the mod folder itself otherwise.
    static std::filesystem::path modRoot(const std::filesystem::path& mod,const std::set<std::string>& gameNames){
        std::vector<std::filesystem::path> level{mod};
        for(unsigned depth=0;depth<=3&&!level.empty();++depth){
            std::vector<std::filesystem::path> next;
            for(auto& folder:level){
                std::error_code error;bool game=false;
                for(auto& entry:std::filesystem::directory_iterator(folder,error)){
                    if(gameNames.count(folded(entry.path().filename().string())))game=true;
                    else if(entry.is_directory(error))next.push_back(entry.path());
                }
                if(game)return folder;
            }
            level=std::move(next);
        }
        return mod;
    }
    // Indexes `start` (a file or a folder) by paths relative to `base`, the mod's root.
    void add(const std::filesystem::path& start,const std::filesystem::path& base,const std::string& name,const char* tag){
        std::error_code error;unsigned count=0;
        auto index=[&](const std::filesystem::path& file){
            std::string key;for(const auto& part:file.lexically_relative(base)){if(!key.empty())key+='/';key+=folded(part.string());}
            auto extension=folded(file.extension().string());
            if(extension==".exe"||extension==".dll"||extension==".asi"){
                NFS_RUNTIME_LOG(ANDROID_LOG_WARN,tag,"Mod %s: %s is program code and cannot run here (only data files are replaced)",name.c_str(),key.c_str());
                return;
            }
            files_[key]=File{file,name};++count;  // a later mod replaces an earlier one
        };
        if(std::filesystem::is_regular_file(start,error))index(start);
        else for(auto it=std::filesystem::recursive_directory_iterator(start,error);!error&&it!=std::filesystem::recursive_directory_iterator();it.increment(error))
            if(it->is_regular_file(error))index(it->path());
        if(!count)return;
        for(auto& mod:mods_)if(mod.first==name){mod.second+=count;return;}
        mods_.emplace_back(name,count);
    }
    bool enabled_=true;
    std::unordered_map<std::string,File> files_;
    std::vector<std::pair<std::string,unsigned>> mods_;
    std::set<std::string> used_;
};
