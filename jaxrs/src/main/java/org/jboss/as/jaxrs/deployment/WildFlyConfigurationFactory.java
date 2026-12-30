/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.jboss.as.jaxrs.deployment;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.jboss.as.jaxrs.logging.JaxrsLogger;
import org.jboss.resteasy.spi.ResteasyConfiguration;
import org.jboss.resteasy.spi.config.Configuration;
import org.jboss.resteasy.spi.config.ConfigurationFactory;
import org.jboss.resteasy.spi.config.DefaultConfiguration;
import org.wildfly.security.manager.WildFlySecurityManager;

/**
 * The {@link ConfigurationFactory} RESTEasy uses inside WildFly, discovered through
 * {@code META-INF/services} and selected because {@link #priority()} returns the lowest ranking.
 *
 * <p>
 * A deployment registers itself with {@link #register(ClassLoader, boolean, Map)} and is looked up again by the
 * thread context class loader. Each registration holds the factory RESTEasy would otherwise have used, which is
 * {@code ConfigConfigurationFactory} when the deployment can load the MicroProfile Config integration, and the
 * {@code jaxrs} subsystem attribute values.
 * </p>
 *
 * <p>
 * The {@link Configuration} returned by the delegate is wrapped so that the subsystem values are consulted only when
 * the delegate resolves nothing. A value from {@code web.xml}, MicroProfile Config, a system property or an
 * environment variable therefore takes precedence over a subsystem value. The returned {@code Configuration} is
 * wrapped rather than the {@link ResteasyConfiguration} passed in, because {@code ConfigConfigurationFactory}
 * discards that argument.
 * </p>
 *
 * <p>
 * A single instance is shared by the whole server, so a registration is removed again when its deployment is
 * undeployed. Until a deployment registers, and for any thread whose context class loader has no registration,
 * resolution falls back to RESTEasy's {@link DefaultConfiguration} and no subsystem values are layered in.
 * </p>
 *
 * @author <a href="mailto:jperkins@redhat.com">James R. Perkins</a>
 */
public class WildFlyConfigurationFactory implements ConfigurationFactory {
    private static final ConfigurationFactory DEFAULT = () -> Integer.MAX_VALUE;
    private final Map<ClassLoader, Registration> delegates;

    public WildFlyConfigurationFactory() {
        delegates = new ConcurrentHashMap<>();
    }

    /**
     * Returns the factory RESTEasy resolved for this server.
     *
     * @return the factory
     *
     * @throws IllegalStateException if the resolved factory is not a {@code WildFlyConfigurationFactory}, which means
     *                               another factory on the class path outranked it
     */
    static WildFlyConfigurationFactory getInstance() {
        final ConfigurationFactory result = ConfigurationFactory.getInstance();
        if (!(result instanceof WildFlyConfigurationFactory)) {
            throw JaxrsLogger.JAXRS_LOGGER.invalidConfigurationFactory(result == null ? null : result.getClass());
        }
        return (WildFlyConfigurationFactory) result;
    }

    /**
     * Registers the configuration for a deployment, replacing any registration already held for the class loader.
     *
     * @param classLoader  the deployment class loader the registration is looked up by
     * @param useMpConfig  {@code true} to resolve through the MicroProfile Config integration, which requires the
     *                     deployment to be able to load {@code org.jboss.resteasy.microprofile.config}
     * @param configValues the {@code jaxrs} subsystem attribute values, keyed by RESTEasy property name, used when
     *                     nothing else resolves the property
     */
    void register(final ClassLoader classLoader, final boolean useMpConfig, final Map<String, String> configValues) {
        delegates.put(classLoader, new Registration(createDelegate(classLoader, useMpConfig), new SubsystemResteasyConfiguration(configValues)));
    }

    /**
     * Removes the registration for a deployment. Does nothing if the class loader is not registered.
     *
     * @param classLoader the deployment class loader
     */
    void unregister(final ClassLoader classLoader) {
        delegates.remove(classLoader);
    }


    /**
     * Returns a configuration for the deployment registered against the thread context class loader, layering the
     * subsystem values under whatever the delegate resolves.
     *
     * @return the configuration, resolving without subsystem values if the class loader is not registered
     */
    @Override
    public Configuration getConfiguration() {
        final Registration registration = getRegistration();
        if (registration == null) {
            return new DefaultConfiguration();
        }
        return registration.getConfiguration();
    }

    /**
     * Returns a configuration for the deployment registered against the thread context class loader, layering the
     * subsystem values under whatever the delegate resolves.
     *
     * @param config the configuration the delegate resolves values from, may be {@code null} to let the delegate
     *               resolve one from the RESTEasy context
     *
     * @return the configuration, resolving without subsystem values if the class loader is not registered
     */
    @Override
    public Configuration getConfiguration(final ResteasyConfiguration config) {
        final Registration registration = getRegistration();
        if (registration == null) {
            return new DefaultConfiguration(config);
        }
        return registration.getConfiguration(config);
    }

    /**
     * {@return {@code 0}, the lowest ranking, so that RESTEasy selects this factory over its own}
     */
    @Override
    public int priority() {
        return 0;
    }

    private Registration getRegistration() {
        return delegates.get(WildFlySecurityManager.getCurrentContextClassLoaderPrivileged());
    }

    private static ConfigurationFactory createDelegate(final ClassLoader classLoader, final boolean useMpConfig) {
        if (useMpConfig) {
            // Safely load this and have a default. This way we won't fail using RESTEasy.
            try {
                final Constructor<? extends ConfigurationFactory> constructor =
                        getMpConfigFactory(classLoader).getConstructor();
                return constructor.newInstance();
            } catch (NoSuchMethodException | InvocationTargetException | InstantiationException |
                     IllegalAccessException | ClassNotFoundException e) {
                JaxrsLogger.JAXRS_LOGGER.failedToLoadConfigurationFactory(e.getMessage());
            }
        }
        return DEFAULT;
    }

    @SuppressWarnings("unchecked")
    private static Class<? extends ConfigurationFactory> getMpConfigFactory(final ClassLoader classLoader) throws ClassNotFoundException {
        return (Class<? extends ConfigurationFactory>) Class.forName("org.jboss.resteasy.microprofile.config.ConfigConfigurationFactory", false, classLoader);
    }

    /**
     * What a single deployment registered: the factory RESTEasy would otherwise have used and the subsystem values
     * to fall back on.
     *
     * @param delegate the factory the deployment resolves through first
     * @param defaults the subsystem values, already wrapped so RESTEasy's own type conversion is reused
     */
    private record Registration(ConfigurationFactory delegate, Configuration defaults) {

        /**
         * Wraps the subsystem values in a {@link DefaultConfiguration} so that converting a value to the requested
         * type is handled by RESTEasy rather than reimplemented here.
         *
         * @param delegate the factory the deployment resolves through first
         * @param defaults the subsystem values, keyed by RESTEasy property name
         */
        private Registration(ConfigurationFactory delegate, ResteasyConfiguration defaults) {
            this(delegate, new DefaultConfiguration(defaults));
        }

        /**
         * {@return a configuration that resolves through the delegate and falls back to the subsystem values}
         */
        Configuration getConfiguration() {
            return new WildFlyConfiguration(delegate.getConfiguration(), defaults);
        }

        /**
         * Returns a configuration that resolves through the delegate and falls back to the subsystem values.
         *
         * @param configuration the configuration the delegate resolves values from, may be {@code null} to let the
         *                      delegate resolve one from the RESTEasy context
         *
         * @return the configuration
         */
        Configuration getConfiguration(final ResteasyConfiguration configuration) {
            if (configuration == null) {
                return new WildFlyConfiguration(delegate.getConfiguration(), defaults);
            }
            return new WildFlyConfiguration(delegate.getConfiguration(configuration), defaults);
        }
    }

    /**
     * Exposes the {@code jaxrs} subsystem values as a {@link ResteasyConfiguration} so they can be handed to a
     * {@link DefaultConfiguration}. A parameter and an init parameter are the same thing here, as the subsystem has
     * only one value for a given property.
     *
     * @param values the subsystem values, keyed by RESTEasy property name
     */
    private record SubsystemResteasyConfiguration(Map<String, String> values) implements ResteasyConfiguration {

        /**
         * {@return the subsystem value for the property, or {@code null} if the subsystem has none}
         */
        @Override
        public String getParameter(final String name) {
            return values.get(name);
        }

        /**
         * {@return the names of every property the subsystem has a value for}
         */
        @Override
        public Set<String> getParameterNames() {
            return values.keySet();
        }

        /**
         * {@return the subsystem value for the property, or {@code null} if the subsystem has none}
         */
        @Override
        public String getInitParameter(final String name) {
            return values.get(name);
        }

        /**
         * {@return the names of every property the subsystem has a value for}
         */
        @Override
        public Set<String> getInitParameterNames() {
            return values.keySet();
        }
    }

    /**
     * Resolves through the delegate and falls back to the subsystem values, making the subsystem the weakest source
     * for any property.
     *
     * @param delegate the configuration asked first
     * @param defaults the subsystem values, asked only when the delegate resolves nothing
     */
    private record WildFlyConfiguration(Configuration delegate, Configuration defaults) implements Configuration {

        /**
         * {@inheritDoc}
         *
         * <p>
         * The subsystem value is used only if the delegate returns an empty value.
         * </p>
         */
        @Override
        public <T> Optional<T> getOptionalValue(final String name, final Class<T> type) {
            final Optional<T> value = delegate.getOptionalValue(name, type);
            return value.or(() -> defaults.getOptionalValue(name, type));
        }

        /**
         * {@inheritDoc}
         *
         * <p>
         * The subsystem value is used only if the delegate returns an empty value.
         * </p>
         */
        @Override
        public <T> T getValue(final String name, final Class<T> type) {
            final Optional<T> value = delegate.getOptionalValue(name, type);
            return value.orElseGet(() -> defaults.getValue(name, type));
        }
    }
}
