/*
 * This file is part of Baritone.
 *
 * Baritone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Baritone is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Baritone.  If not, see <https://www.gnu.org/licenses/>.
 */

package baritone.command.defaults;

import baritone.Baritone;
import baritone.api.IBaritone;
import baritone.api.command.Command;
import baritone.api.command.argument.IArgConsumer;
import baritone.api.command.datatypes.ForBlockOptionalMeta;
import baritone.api.command.exception.CommandException;
import baritone.api.utils.BlockOptionalMeta;
import baritone.api.utils.BlockOptionalMetaLookup;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

public class WoodsCommand extends Command {

    public WoodsCommand(IBaritone baritone) {
        super(baritone, "woods", "trees");
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        if (!Baritone.settings().allowPlace.value) {
            logDirect("Woods needs allowPlace to climb trees with logs, but allowPlace is false. Not starting.");
            logDirect("Turn it on with: " + Baritone.settings().prefix.value + "set allowPlace true");
            return;
        }
        int trees = args.getAsOrDefault(Integer.class, 0);
        List<BlockOptionalMeta> boms = new ArrayList<>();
        while (args.hasAny()) {
            boms.add(args.getDatatypeFor(ForBlockOptionalMeta.INSTANCE));
        }
        BlockOptionalMetaLookup filter = boms.isEmpty() ? null : new BlockOptionalMetaLookup(boms.toArray(new BlockOptionalMeta[0]));
        ((Baritone) baritone).getWoodsProcess().woods(trees, filter);
        logDirect(String.format("Cutting %s trees of %s",
                trees > 0 ? String.valueOf(trees) : "all nearby",
                filter == null ? "any log type" : boms.toString()));
    }

    @Override
    public Stream<String> tabComplete(String label, IArgConsumer args) throws CommandException {
        args.getAsOrDefault(Integer.class, 0);
        while (args.has(2)) {
            args.getDatatypeFor(ForBlockOptionalMeta.INSTANCE);
        }
        return args.tabCompleteDatatype(ForBlockOptionalMeta.INSTANCE);
    }

    @Override
    public String getShortDesc() {
        return "Cut down whole trees, one at a time";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "The woods command walks to the closest tree base and cuts down the whole tree, from the bottom up,",
                "then picks up the drops and moves on to the next tree.",
                "",
                "Any log type counts by default (oak, spruce, birch, jungle, acacia, dark oak, mangrove, cherry,",
                "pale oak, crimson and warped stems). Only natural trees are cut (they need non player placed leaves).",
                "To reach high logs it pillars up with logs from your inventory instead of dirt, and never parkours.",
                "",
                "Usage:",
                "> woods - cut every tree nearby, any log type.",
                "> woods <trees> - stop after cutting this many trees.",
                "> woods <trees> <block> [block...] - only these log types, e.g. woods 5 oak_log birch_log",
                "> woods <block> [block...] - every nearby tree of these log types."
        );
    }
}
