package io.freemytv;

/** Common interface for live bidirectional voice sessions (Gemini Live or OpenAI Realtime). */
interface LiveSession {
    void run() throws Exception;
    void button();
    void close();
    boolean leftForApp();
}
