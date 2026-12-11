/*
 * Copyright (C) 2026 The MegaMek Team. All Rights Reserved.
 *
 * This file is part of MekHQ.
 *
 * MekHQ is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License (GPL),
 * version 3 or (at your option) any later version,
 * as published by the Free Software Foundation.
 *
 * MekHQ is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty
 * of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * A copy of the GPL should have been included with this project;
 * if not, see <https://www.gnu.org/licenses/>.
 *
 * NOTICE: The MegaMek organization is a non-profit group of volunteers
 * creating free software for the BattleTech community.
 *
 * MechWarrior, BattleMech, `Mech and AeroTech are registered trademarks
 * of The Topps Company, Inc. All Rights Reserved.
 *
 * Catalyst Game Labs and the Catalyst Game Labs logo are trademarks of
 * InMediaRes Productions, LLC.
 *
 * MechWarrior Copyright Microsoft Corporation. MekHQ was created under
 * Microsoft's "Game Content Usage Rules"
 * <https://www.xbox.com/en-US/developers/rules> and it is not endorsed by or
 * affiliated with Microsoft.
 */
package mekhq.gui;

import static mekhq.utilities.MHQInternationalization.getFormattedText;
import static mekhq.utilities.MHQInternationalization.getText;

import java.awt.image.BufferedImage;
import java.io.File;
import java.io.FilenameFilter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;
import javax.swing.JFrame;
import javax.swing.SwingWorker;

import jakarta.annotation.Nullable;
import megamek.client.ui.clientGUI.boardview.gpu.GpuHost;
import megamek.client.ui.clientGUI.boardview.gpu.GpuStartWindow;
import megamek.client.ui.clientGUI.boardview.gpu.StartMenuItem;
import megamek.client.ui.clientGUI.boardview.gpu.StartMenuItem.Button;
import megamek.client.ui.clientGUI.boardview.gpu.StartMenuItem.Emphasis;
import megamek.client.ui.clientGUI.boardview.gpu.StartScreenContent;
import megamek.client.ui.clientGUI.boardview.gpu.StartScreenContent.StarChart;
import megamek.common.preference.PreferenceManager;
import megamek.common.ui.AppIcons;
import megamek.logging.MMLogger;
import mekhq.MHQConstants;
import mekhq.MekHQ;
import mekhq.Utilities;
import mekhq.campaign.Campaign;
import mekhq.campaign.NewPlayerQuickstart;
import mekhq.gui.dialog.DataLoadingDialog;
import mekhq.gui.dialog.MHQOptionsTreeDialog;
import mekhq.gui.dialog.NewPlayerQuickstartDialog;
import mekhq.gui.gdx.hub.CampaignHub;
import mekhq.gui.gdx.hub.NewCampaignFlow;

/**
 * MekHQ's start screen, shown in the suite's native start window: the MekHQ art, the greeting and a menu to continue
 * the last campaign, start or load one, start the new player quickstart, or open a campaign in the experimental
 * command post. It ends once a campaign has loaded and the campaign's own window or the command post takes over, and
 * {@link MekHQ#restart} shows it again.
 */
public final class MHQStartScreen extends StartScreenContent {
    private static final MMLogger LOGGER = MMLogger.create(MHQStartScreen.class);

    /** Campaign saves: any .cpnx, .cpnx.gz or .xml file but the client settings. */
    public static final FilenameFilter SAVE_FILTER = (dir, name) -> {
        String lower = name.toLowerCase(Locale.ROOT);
        return (lower.endsWith(".cpnx") || lower.endsWith(".cpnx.gz") || lower.endsWith(".xml"))
              && !lower.equals(PreferenceManager.DEFAULT_CFG_FILE_NAME.toLowerCase(Locale.ROOT));
    };

    private static final String STAR_CHART_FACTIONS = "data/universe/factions";
    /** With no campaign to continue, the star map shows the Inner Sphere in 3025 around the mercenaries' hub. */
    private static final String STAR_CHART_DATE = "3025-01-01";
    private static final String STAR_CHART_FOCUS = "Galatea";

    private final MekHQ app;
    /** Hidden; owns the forms the menu opens, which the start window keeps above itself. */
    private final JFrame anchor;
    private volatile @Nullable File lastSave;
    /** The campaign to continue, looked for on a thread of its own as the screen shows; holds null when there is none. */
    private final CompletableFuture<File> lastSaveFound = new CompletableFuture<>();
    /**
     * The star map around the campaign to continue, where and when it is, once the last save is known; or, for a
     * scenario's forms, around the open campaign.
     */
    private final CompletableFuture<StarChart> starChart;
    /** EDT: a campaign is loading, so the menu does nothing until it fails. */
    private boolean loading;

    private MHQStartScreen(MekHQ app) {
        this.app = app;
        anchor = new JFrame(MHQConstants.PROJECT_NAME);
        AppIcons.apply(anchor, "mekhq");
        starChart = lastSaveFound.thenApplyAsync(save -> chart(save == null ? new StartStarChart.Whereabouts(null,
              null) : StartStarChart.whereabouts(save)));
    }

    private MHQStartScreen(MekHQ app, JFrame owner, StartStarChart.Whereabouts here) {
        this.app = app;
        anchor = owner;
        starChart = CompletableFuture.supplyAsync(() -> chart(here));
    }

    /** EDT: shows the start screen, with the greeting when {@code greet}, as MekHQ starts. */
    public static void show(MekHQ app, boolean greet) {
        MHQStartScreen screen = new MHQStartScreen(app);
        GpuStartWindow.install(screen.anchor, screen);
        GpuStartWindow.open(greet);
        screen.findLastSave();
    }

    /**
     * How the native Host, Connect and Load game forms a scenario opens look: MekHQ's art over the star map around
     * where {@code campaign} is, when it is. {@code owner} is the campaign's window.
     */
    public static StartScreenContent gameForms(MekHQ app, Campaign campaign, JFrame owner) {
        String system = campaign.getCurrentSystem() == null ? null : campaign.getCurrentSystem().getId();
        return new MHQStartScreen(app, owner, new StartStarChart.Whereabouts(campaign.getLocalDate().toString(),
              system));
    }

    @Override
    public String title() {
        return MHQConstants.PROJECT_NAME;
    }

    @Override
    public String icons() {
        return "mekhq";
    }

    @Override
    public @Nullable File art() {
        // The largest; the screen scales it down to the window
        return new File(app.getIconPackage().getStartupScreenImagesScreenImages().lastEntry().getValue());
    }

    @Override
    public @Nullable StarChart starChart() {
        try {
            return starChart.get();
        } catch (ExecutionException e) {
            LOGGER.warn("The start screen has no star chart: {}", e.getMessage());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /**
     * The star map around where a campaign's force is, when it is; where it cannot tell, the Inner Sphere in 3025
     * around Galatea.
     */
    private static @Nullable StarChart chart(StartStarChart.Whereabouts whereabouts) {
        String date = whereabouts.date() == null ? STAR_CHART_DATE : whereabouts.date();
        String[] focus = whereabouts.system() == null ? new String[] { STAR_CHART_FOCUS }
              : new String[] { whereabouts.system(), STAR_CHART_FOCUS };
        return StartStarChart.read(new File(MHQConstants.PLANETARY_SYSTEM_DIRECTORY_PATH, "canon_systems.zip"),
              new File(STAR_CHART_FACTIONS), date, focus);
    }

    @Override
    public @Nullable BufferedImage logo() {
        // The art carries MekHQ's logo
        return null;
    }

    @Override
    public String greetingOverline() {
        return getFormattedText("StartScreen.link", MHQConstants.VERSION);
    }

    @Override
    public String greeting() {
        return getText("StartScreen.welcome");
    }

    @Override
    public List<String> tips() {
        return List.of();
    }

    @Override
    public String version() {
        return getFormattedText("StartScreen.version", MHQConstants.VERSION);
    }

    @Override
    public boolean tipAtTop() {
        return true;
    }

    @Override
    public Ambience ambience() {
        return Ambience.COMMAND;
    }

    @Override
    public List<StartMenuItem> menu() {
        List<StartMenuItem> menu = new ArrayList<>();
        File save = lastSave;
        if (save != null) {
            menu.add(new Button(getText("StartScreen.continue"), saveTitle(save.getName()) + "  \u00b7  "
                  + ago(save.lastModified()), Emphasis.PRIMARY, () -> startCampaign(save)));
        }
        menu.add(new Button(getText("btnNewCampaign.text"), save == null ? Emphasis.PRIMARY : Emphasis.SECONDARY,
              () -> startCampaign(null)));
        menu.add(new Button(getText("btnLoadCampaign.text"), Emphasis.SECONDARY, this::loadCampaign));
        menu.add(new Button(getText("StartScreen.quickstart"), Emphasis.SECONDARY, this::quickstart));
        menu.add(new Button(getText("StartScreen.hq"), save == null ? getText("StartScreen.hqPick") : saveTitle(save
              .getName()), Emphasis.SECONDARY, () -> openHub(save)));
        menu.add(new Button(getText("StartScreen.hqNew"), Emphasis.SECONDARY, this::newInHub));
        return menu;
    }

    /** EDT: starts a new campaign in the command post's own flow, in the start screen's window. */
    private void newInHub() {
        if (!loading) {
            GpuHost.show(new NewCampaignFlow(app, anchor));
        }
    }

    @Override
    public void settings() {
        new MHQOptionsTreeDialog(anchor).setVisible(true);
    }

    @Override
    public void quit() {
        System.exit(0);
    }

    /** A save's file name without its extension, as Continue names it. */
    static String saveTitle(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        for (String extension : List.of(".cpnx.gz", ".cpnx", ".xml")) {
            if (lower.endsWith(extension)) {
                return fileName.substring(0, fileName.length() - extension.length());
            }
        }
        return fileName;
    }

    /** Searches for the newest save off the EDT, as a large campaigns directory takes a while, then offers it. */
    private void findLastSave() {
        String directory = MekHQ.getCampaignsDirectory().getValue();
        new SwingWorker<File, Void>() {
            @Override
            protected File doInBackground() {
                try {
                    File found = Utilities.lastFileModified(directory, SAVE_FILTER);
                    lastSaveFound.complete(found);
                    return found;
                } catch (RuntimeException ex) {
                    lastSaveFound.complete(null);
                    throw ex;
                }
            }

            @Override
            protected void done() {
                try {
                    lastSave = get();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } catch (ExecutionException ex) {
                    LOGGER.error(ex, "Unable to find the last campaign save in {}", directory);
                }
                if (lastSave != null) {
                    GpuStartWindow.menuChanged();
                }
            }
        }.execute();
    }

    private void loadCampaign() {
        if (!loading) {
            FileDialogs.openCampaign(anchor).ifPresent(this::startCampaign);
        }
    }

    /**
     * EDT: builds a fresh New Player Quickstart campaign over the start screen, which then gives way to the campaign's
     * window where the player is welcomed; the screen stays when building fails.
     */
    private void quickstart() {
        if (loading || new NewPlayerQuickstartDialog(anchor).wasCanceled()) {
            return;
        }
        loading = true;
        DataLoadingDialog.newPlayerQuickstart(anchor, app, whenLoaded(campaign -> GpuStartWindow.uninstall(() -> {
            anchor.dispose();
            app.activateCampaign(campaign);
            NewPlayerQuickstart.welcome(campaign);
        }))).setVisible(true);
    }

    /**
     * EDT: loads the campaign in {@code save}, or one the player picks when null, into the experimental command post
     * instead of the campaign's window.
     */
    private void openHub(@Nullable File save) {
        if (loading) {
            return;
        }
        if (save != null) {
            load(save, campaign -> CampaignHub.open(app, campaign, anchor));
        } else {
            FileDialogs.openCampaign(anchor).ifPresent(file -> load(file,
                  campaign -> CampaignHub.open(app, campaign, anchor)));
        }
    }

    /**
     * EDT: loads the campaign in {@code file}, or starts a new one when null, over the start screen, which then gives way
     * to the campaign's window; the screen stays when loading fails.
     */
    private void startCampaign(@Nullable File file) {
        load(file, campaign -> GpuStartWindow.uninstall(() -> {
            anchor.dispose();
            app.activateCampaign(campaign);
        }));
    }

    /**
     * EDT: loads the campaign in {@code file}, or starts a new one when null, over the start screen, and hands it to
     * {@code loaded}; the screen stays when loading fails.
     */
    private void load(@Nullable File file, Consumer<Campaign> loaded) {
        if (loading) {
            return;
        }
        loading = true;
        new DataLoadingDialog(anchor, app, file, false, whenLoaded(loaded)).setVisible(true);
    }

    /** Hands a campaign that has loaded to {@code loaded}; when loading failed, the menu works again. */
    private Consumer<Campaign> whenLoaded(Consumer<Campaign> loaded) {
        return campaign -> {
            if (campaign == null) {
                loading = false;
                return;
            }
            loaded.accept(campaign);
        };
    }
}
