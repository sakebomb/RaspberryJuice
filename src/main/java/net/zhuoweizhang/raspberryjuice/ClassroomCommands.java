package net.zhuoweizhang.raspberryjuice;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/**
 * {@code /rj freeze}, {@code /rj unfreeze}, and {@code /rj reset}. The permission in
 * {@code plugin.yml} is checked again here so a mis-registered command cannot skip it.
 */
final class ClassroomCommands implements CommandExecutor {

	static final String PERMISSION = "raspberryjuice.classroom.teacher";

	private final RaspberryJuicePlugin plugin;

	ClassroomCommands(RaspberryJuicePlugin plugin) {
		this.plugin = plugin;
	}

	@Override
	public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
		if (!sender.hasPermission(PERMISSION)) {
			sender.sendMessage(PlainText.component("You do not have permission to use this command."));
			return true;
		}
		if (args.length != 2) {
			usage(sender);
			return true;
		}
		switch (args[0]) {
			case "freeze" -> setFrozen(sender, args[1], true);
			case "unfreeze" -> setFrozen(sender, args[1], false);
			case "reset" -> PlotReset.run(plugin, sender, args[1]);
			default -> usage(sender);
		}
		return true;
	}

	private void setFrozen(CommandSender sender, String name, boolean freeze) {
		if (!freeze) {
			sender.sendMessage(PlainText.component(plugin.unfreeze(name)
				? "Unfroze " + name + "'s socket."
				: "No online or frozen player named " + name + "."));
			return;
		}
		Player target = plugin.getNamedPlayer(name);
		if (target == null) {
			sender.sendMessage(PlainText.component("No online player named " + name + "."));
			return;
		}
		plugin.freeze(target);
		sender.sendMessage(PlainText.component("Froze " + name + "'s socket."));
		if (!plugin.requiresPlayerToken()) {
			sender.sendMessage(PlainText.component("player-tokens is empty, so this stops only scripts "
				+ "that called setPlayer(" + name + "). One that names nobody, or another player, still runs."));
		}
	}

	private static void usage(CommandSender sender) {
		sender.sendMessage(PlainText.component(
			"Usage: /rj <freeze|unfreeze|reset> <player>. One name per call. "
			+ "Reset sets that plot to air, including any overlap, and is permanent. "
			+ "It does not refund the entity cap. A reset over the size ceiling changes nothing."));
	}
}
