package ac.grim.grimac.utils.data.webhook.discord;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class EmbedTest {
    @Test
    void deserializesImageAndThumbnailIntoTheirOwnFields() {
        JsonObject json = new JsonObject();
        json.addProperty("description", "alert");
        JsonObject image = new JsonObject();
        image.addProperty("url", "https://example.com/image.png");
        json.add("image", image);
        JsonObject thumbnail = new JsonObject();
        thumbnail.addProperty("url", "https://example.com/thumbnail.png");
        json.add("thumbnail", thumbnail);

        Embed embed = new Embed(json);

        assertEquals("https://example.com/image.png", embed.imageURL());
        assertEquals("https://example.com/thumbnail.png", embed.thumbnailURL());

        JsonObject roundTrip = embed.toJson();
        assertEquals("https://example.com/image.png", roundTrip.getAsJsonObject("image").get("url").getAsString());
        assertEquals("https://example.com/thumbnail.png", roundTrip.getAsJsonObject("thumbnail").get("url").getAsString());
    }

    @Test
    void thumbnailOnlyDoesNotBecomeAnImage() {
        JsonObject json = new JsonObject();
        json.addProperty("description", "alert");
        JsonObject thumbnail = new JsonObject();
        thumbnail.addProperty("url", "https://example.com/thumbnail.png");
        json.add("thumbnail", thumbnail);

        Embed embed = new Embed(json);

        assertNull(embed.imageURL());
        assertEquals("https://example.com/thumbnail.png", embed.thumbnailURL());
        assertNull(embed.toJson().get("image"));
    }
}
