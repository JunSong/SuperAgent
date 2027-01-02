package com.superagent.core.file;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Persistence SPI for work files. Besides the files themselves it keeps which chat replies produced each one
 * (a file revised in a later reply is linked from both), so a conversation shows its file cards after reload.
 */
public interface WorkFileStore {

    /** Inserts or replaces by id. */
    void save(WorkFile file);

    Optional<WorkFile> find(String id);

    /**
     * Live files the owner gave the instruction for, or made by one of {@code agentIds}; newest first. A null
     * owner lists only the agents' files.
     */
    List<WorkFile> listFor(String owner, Collection<String> agentIds);

    /** The files with these ids, live or in the trash, in no particular order; unknown ids are left out. */
    default List<WorkFile> findAll(Collection<String> ids) {
        return ids.stream().distinct().map(this::find).flatMap(Optional::stream).toList();
    }

    /**
     * Files the owner gave the instruction for, made by one of {@code agentIds}, or named in {@code fileIds}: live or
     * in the trash, each once, in no particular order.
     */
    default List<WorkFile> reachable(String owner, Collection<String> agentIds, Collection<String> fileIds) {
        return java.util.stream.Stream.concat(listAll().stream(), listDeleted().stream())
                .filter(f -> f.owner().equals(owner) || (f.agentId() != null && agentIds.contains(f.agentId()))
                        || fileIds.contains(f.id())).toList();
    }

    /** Live files nobody has tagged yet (oldest first), for the tagger. */
    List<WorkFile> untagged(int limit);

    /** Every live file of the company (for reconciling the knowledge index against them). */
    default List<WorkFile> listAll() {
        return List.of();
    }


    /** Records that the chat reply {@code messageId} produced (or revised) {@code fileId}. Idempotent. */
    void link(String fileId, String sessionId, String messageId);

    /** fileId → the chat replies that produced it. */
    Map<String, List<String>> messages(Collection<String> fileIds);

    /** Live files per {@link WorkFile#storage()} (the storage channel their content is in). */
    Map<String, Long> countByStorage();

    /** Bytes of the live files whose content this platform stores; linked files (a URL) have none. */
    default long storedBytes() {
        return 0;
    }

    /** Deleted files of the company (the trash), most recently deleted first. */
    default List<WorkFile> listDeleted() {
        return List.of();
    }

    /** Every file (live or in the trash) whose content is in {@code storage}; for moving a channel's files. */
    default List<WorkFile> listByStorage(String storage) {
        return List.of();
    }

    /** Removes the file's row and its chat links (its content is removed by the caller). */
    default void remove(String id) {
    }

    /** Live and trashed files with their bytes, per storage channel. */
    default Map<String, StorageUse> storageUse() {
        return Map.of();
    }

    record StorageUse(String storage, long liveFiles, long liveBytes, long trashFiles, long trashBytes) {
    }

    /** The modalities a task's attached files need (text, vision…): what the router must not hand to a text-only model. */
    default java.util.Set<String> modalitiesOfTask(String taskId) {
        return java.util.Set.of();
    }
}
