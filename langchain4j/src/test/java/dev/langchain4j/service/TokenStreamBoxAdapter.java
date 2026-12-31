package dev.langchain4j.service;

import dev.langchain4j.spi.services.TokenStreamAdapter;
import java.lang.reflect.Type;

/**
 * Test {@link TokenStreamAdapter} for {@link TokenStreamBox}, registered via
 * {@code META-INF/services/dev.langchain4j.spi.services.TokenStreamAdapter}.
 */
public class TokenStreamBoxAdapter implements TokenStreamAdapter {

    @Override
    public boolean canAdaptTokenStreamTo(Type type) {
        return type == TokenStreamBox.class;
    }

    @Override
    public Object adapt(TokenStream tokenStream) {
        return new TokenStreamBox(tokenStream);
    }
}
