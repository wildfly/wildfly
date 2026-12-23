/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.wildfly.clustering.ejb.cache.bean;

/**
 * A bean metadata with a lifecycle.
 * @author Paul Ferraro
 */
public interface BeanMetaData<K> extends org.wildfly.clustering.ejb.bean.BeanMetaData<K>, AutoCloseable {
    @Override
    void close();
}
