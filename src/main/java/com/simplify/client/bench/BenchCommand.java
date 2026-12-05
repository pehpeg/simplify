package com.simplify.client.bench;

import net.minecraft.command.CommandBase;
import net.minecraft.command.ICommandSender;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.text.TextComponentString;

import java.util.Collections;
import java.util.List;

/** Client command: /simplify bench */
public class BenchCommand extends CommandBase {
    @Override
    public String getName() {
        return "simplify";
    }

    @Override
    public String getUsage(ICommandSender sender) {
        return "/simplify bench  - measures FPS with Simplify on vs off (stand still, ~40 s)";
    }

    @Override
    public int getRequiredPermissionLevel() {
        return 0;
    }

    @Override
    public boolean checkPermission(MinecraftServer server, ICommandSender sender) {
        return true;
    }

    @Override
    public void execute(MinecraftServer server, ICommandSender sender, String[] args) {
        if (args.length >= 1 && (args[0].equalsIgnoreCase("bench") || args[0].equalsIgnoreCase("benchmark"))) {
            Benchmark.start();
        } else {
            sender.sendMessage(new TextComponentString(getUsage(sender)));
        }
    }

    @Override
    public List<String> getTabCompletions(MinecraftServer server, ICommandSender sender, String[] args, net.minecraft.util.math.BlockPos pos) {
        return args.length == 1 ? getListOfStringsMatchingLastWord(args, "bench") : Collections.<String>emptyList();
    }
}
