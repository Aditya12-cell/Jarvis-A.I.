public class Config {
    public static void main(String[] args) {
        String apiKey = System.getenv("GEMINI_API_KEY");

        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException(
                "GEMINI_API_KEY environment variable is not set."
            );
        }

        System.out.println("Gemini API key loaded successfully.");
    }
}