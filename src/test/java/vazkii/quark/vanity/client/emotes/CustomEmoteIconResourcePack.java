package vazkii.quark.vanity.client.emotes;

import net.minecraft.client.resources.FolderResourcePack;
import vazkii.quark.vanity.feature.EmoteSystem;

public final class CustomEmoteIconResourcePack extends FolderResourcePack {
    public CustomEmoteIconResourcePack() {
        super(EmoteSystem.emotesDir);
    }

    @Override
    public String getPackName() {
        return "quark-emote-pack";
    }
}
