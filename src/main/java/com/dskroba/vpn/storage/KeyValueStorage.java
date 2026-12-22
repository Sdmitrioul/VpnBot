package com.dskroba.vpn.storage;

import java.util.List;

public interface KeyValueStorage<K, V> {
    void save(K key, V value);

    V find(K key);

    void delete(K key);

    List<V> values();

    /**
     * Rewrites the storage so that overwritten and deleted values are no longer kept in its files (only in disk blocks
     * the file system freed). Does nothing for a storage without such files.
     */
    default void compact() {
    }
}