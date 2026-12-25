/*
 * This file is part of spark.
 *
 *  Copyright (c) lucko (Luck) <luck@lucko.me>
 *  Copyright (c) contributors
 *
 *  This program is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package me.lucko.spark.lmili;

import me.lucko.spark.common.sampler.source.ClassSourceLookup;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Field;

public class LMiliClassSourceLookup extends ClassSourceLookup.ByClassLoader {
    private static final Class<?> PLUGIN_CLASS_LOADER;
    private static final Field PLUGIN_FIELD;

    private static final Class<?> PAPER_PLUGIN_CLASS_LOADER;
    private static final Field PAPER_PLUGIN_FIELD;

    static {
        // The legacy Bukkit loader is always present. The Paper loader moved packages across
        // versions, so resolve it leniently: a missing variant simply disables that branch.
        Class<?> pluginClassLoader = null;
        Field pluginField = null;
        try {
            pluginClassLoader = Class.forName("org.bukkit.plugin.java.PluginClassLoader");
            pluginField = pluginClassLoader.getDeclaredField("plugin");
            pluginField.setAccessible(true);
        } catch (ReflectiveOperationException | RuntimeException e) {
            pluginClassLoader = null;
        }
        PLUGIN_CLASS_LOADER = pluginClassLoader;
        PLUGIN_FIELD = pluginField;

        Class<?> paperLoader = null;
        Field paperField = null;
        for (String candidate : new String[]{
                "io.papermc.paper.plugin.entrypoint.classloader.PaperPluginClassLoader",
                "io.papermc.paper.plugin.loader.classloader.PaperPluginClassLoader",
                "io.papermc.paper.plugin.provider.type.paper.PaperPluginClassLoader"
        }) {
            try {
                Class<?> loader = Class.forName(candidate);
                Field field = loader.getDeclaredField("loadedJavaPlugin");
                field.setAccessible(true);
                paperLoader = loader;
                paperField = field;
                break;
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // try the next known package
            }
        }
        PAPER_PLUGIN_CLASS_LOADER = paperLoader;
        PAPER_PLUGIN_FIELD = paperField;
    }

    @Override
    public String identify(ClassLoader loader) throws ReflectiveOperationException {
        if (PLUGIN_CLASS_LOADER != null && PLUGIN_CLASS_LOADER.isInstance(loader)) {
            JavaPlugin plugin = (JavaPlugin) PLUGIN_FIELD.get(loader);
            return plugin.getName();
        } else if (PAPER_PLUGIN_CLASS_LOADER != null && PAPER_PLUGIN_CLASS_LOADER.isInstance(loader)) {
            JavaPlugin plugin = (JavaPlugin) PAPER_PLUGIN_FIELD.get(loader);
            return plugin.getName();
        }
        return null;
    }
}
