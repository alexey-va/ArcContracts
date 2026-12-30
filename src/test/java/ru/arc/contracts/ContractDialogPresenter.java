package ru.arc.contracts;

import java.util.Locale;
import java.util.function.BiConsumer;
import kotlin.Unit;
import org.bukkit.plugin.Plugin;
import ru.arc.paper.menu.PaperDialogRuntime;
import ru.arc.paper.menu.PaperDialogScreen;

/** Drive core's headless presenter and one-use native click sessions without a Minecraft client. */
final class ContractDialogPresenter {
    private ContractDialogPresenter() {}

    static PaperDialogRuntime open(Plugin plugin, BiConsumer<PaperDialogScreen, String> capture) {
        String namespace = plugin.getName().toLowerCase(Locale.ROOT);
        return new PaperDialogRuntime(plugin, (player, screen, session) -> {
            capture.accept(screen, namespace + ":dialog/" + session.getNonce() + "/");
            return Unit.INSTANCE;
        });
    }
}
