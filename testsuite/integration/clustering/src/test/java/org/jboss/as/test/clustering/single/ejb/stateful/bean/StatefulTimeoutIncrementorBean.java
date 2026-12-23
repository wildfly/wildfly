/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.jboss.as.test.clustering.single.ejb.stateful.bean;

import java.util.concurrent.TimeUnit;

import jakarta.ejb.Remote;
import jakarta.ejb.Stateful;
import jakarta.ejb.StatefulTimeout;

/**
 * Incrementor bean variant with a stateful timeout.
 * @author Paul Ferraro
 */
@Stateful
@Remote(Incrementor.class)
@StatefulTimeout(value = 1, unit = TimeUnit.SECONDS)
public class StatefulTimeoutIncrementorBean extends IncrementorBean {

}
