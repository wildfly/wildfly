/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.wildfly.clustering.ejb.cache.bean;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

/**
 * @author Paul Ferraro
 */
public class DefaultBeanMetaData<K> extends DefaultImmutableBeanMetaData<K> implements BeanMetaData<K> {

    private final BeanMetaDataEntry<K> entry;
    private final Runnable mutator;

    public DefaultBeanMetaData(BeanMetaDataEntry<K> entry, Optional<Duration> maxIdle, Runnable mutator) {
        super(entry, maxIdle);
        this.entry = entry;
        this.mutator = mutator;
    }

    @Override
    public void setLastAccessTime(Instant lastAccessTime) {
        // Retain millisecond precision
        this.entry.getLastAccessTime().set(lastAccessTime.truncatedTo(ChronoUnit.MILLIS));
    }

    @Override
    public void close() {
        this.mutator.run();
    }
}
