package com.provenmap.durableagents.spring;

import com.provenmap.durableagents.tool.AgentTool;
import com.provenmap.durableagents.tool.ToolRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.util.ClassUtils;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

/**
 * Finds the public {@link AgentTool} methods on the application's beans and registers them as tools.
 *
 * <p>Spring often puts a proxy in front of a bean, for {@code @Transactional} or a security annotation. The proxy's
 * class does not carry the bean's annotations, so each tool is described by the method as written in the bean's own
 * class, and called through the proxy, so that the transaction or the check still applies.
 */
final class AgentToolBeans {

    private static final Logger log = LoggerFactory.getLogger(AgentToolBeans.class);

    private AgentToolBeans() {}

    /** Registers the tools of every singleton bean. Returns the names of the beans that had some. */
    static List<String> register(ConfigurableListableBeanFactory beans, ToolRegistry registry) {
        List<String> found = new ArrayList<>();
        for (String name : beans.getBeanDefinitionNames()) {
            BeanDefinition definition = beans.getBeanDefinition(name);
            if (definition.isAbstract()) continue;
            Class<?> type;
            try {
                type = beans.getType(name, false);
            } catch (RuntimeException | LinkageError e) {
                continue;
            }
            if (type == null) continue;
            Object bean = null;
            Class<?> written = ClassUtils.getUserClass(type);
            if (Proxy.isProxyClass(type)) {
                // A proxy made from interfaces: only the bean itself knows the class behind it.
                if (!definition.isSingleton()) continue;
                bean = beans.getBean(name);
                written = ClassUtils.getUserClass(AopProxyUtils.ultimateTargetClass(bean));
            }
            if (!hasTools(written)) continue;
            if (!definition.isSingleton()) {
                log.warn("Bean {} has @AgentTool methods but is not a singleton, so they are not registered as tools. "
                        + "A tool is called outside any request or session", name);
                continue;
            }
            if (bean == null) {
                bean = beans.getBean(name);
                written = ClassUtils.getUserClass(AopProxyUtils.ultimateTargetClass(bean));
            }
            try {
                registry.registerAnnotated(bean, written);
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("Could not register the tools of bean " + name + ": " + e.getMessage(), e);
            }
            found.add(name);
        }
        return found;
    }

    private static boolean hasTools(Class<?> type) {
        if (type.isInterface()) return false;
        try {
            for (Method m : type.getMethods()) {
                if (m.isAnnotationPresent(AgentTool.class)) return true;
            }
        } catch (LinkageError e) {
            // A bean class with an optional dependency that is not there. It cannot have been written as a tool.
            return false;
        }
        return false;
    }
}
