package cloud.apocalipse.pz.agent.features.clientstartup;

import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.nio.IntBuffer;
import java.util.Collections;
import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;

/** Render-thread-only artwork. Java2D rasterizes into a bounded, reusable image, including in headless AWT mode. */
final class StartupArtwork {
    private static final int MAX_WIDTH = 1100;
    private static final int MAX_HEIGHT = 240;
    private static final long WELCOME_TIME = TimeUnit.SECONDS.toNanos(5);
    private static final long MESSAGE_TIME = TimeUnit.SECONDS.toNanos(20);
    private static final long TEXT_FADE = TimeUnit.MILLISECONDS.toNanos(700);
    private static final String WELCOME = "Seja bem vindo ao Apocalipse [BR] - O melhor server Brasileiro de Project Zomboid!";
    private static final String WAIT = "Por favor, aguarde enquanto os mods são pré-carregados";
    private static final Color BACKGROUND = new Color(17, 20, 19);
    private static final Color ACCENT = new Color(222, 176, 104);
    private static final Color STATUS = new Color(179, 188, 182);
    private static final Font TITLE_FONT = new Font(Font.SANS_SERIF, Font.BOLD, 28);
    private static final Font STATUS_FONT = new Font(Font.SANS_SERIF, Font.PLAIN, 17);
    private static final Color[] SPINNER = new Color[12];

    static {
        for (int i = 0; i < SPINNER.length; i++) {
            SPINNER[i] = new Color(ACCENT.getRed(), ACCENT.getGreen(), ACCENT.getBlue(), 32 + i * 20);
        }
    }

    private final String[] messages;
    private final IntBuffer pixels = BufferUtils.createIntBuffer(MAX_WIDTH * MAX_HEIGHT);
    private BufferedImage canvas;
    private int texture;
    private int textureWidth;
    private int textureHeight;
    private boolean finalRaster;

    StartupArtwork() {
        var tips = new ArrayList<>(List.of(
            "O pré-carregamento antecipa parte do trabalho necessário para entrar no servidor.",
            "Estamos preparando os scripts para reduzir o trabalho de carregamento durante a conexão.",
            "Carregar os mods com antecedência ajuda a tornar a entrada no servidor mais fluida.",
            "Os mods preparam o conteúdo da sua próxima sessão no Apocalipse [BR]."));
        Collections.shuffle(tips, ThreadLocalRandom.current());
        messages = tips.toArray(String[]::new);
    }

    void draw(int framebufferWidth, int framebufferHeight, long elapsed, String status, float alpha, float transition) {
        // Each raster pixel lands on one framebuffer pixel. Only the central artwork needs a texture.
        int width = Math.min(MAX_WIDTH, framebufferWidth);
        int height = Math.min(MAX_HEIGHT, framebufferHeight);
        if (canvas == null || canvas.getWidth() != width || canvas.getHeight() != height) {
            canvas = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
            finalRaster = false;
        }
        boolean repaint = transition < 1f || !finalRaster;
        if (repaint) {
            paint(width, height, elapsed, status, transition);
            pixels.clear();
            pixels.put(((DataBufferInt) canvas.getRaster().getDataBuffer()).getData()).flip();
        }
        present(framebufferWidth, framebufferHeight, width, height, alpha, repaint);
        finalRaster = transition == 1f;
    }

    private void paint(int width, int height, long elapsed, String status, float transition) {
        Graphics2D graphics = canvas.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            graphics.setColor(BACKGROUND);
            graphics.fillRect(0, 0, width, height);
            int centre = width / 2;
            int middle = height / 2;
            if (transition < 1f) {
                graphics.setComposite(AlphaComposite.SrcOver.derive(1f - transition));
                paintLoading(graphics, width, centre, middle, elapsed, status);
            }
            if (transition > 0f) {
                graphics.setComposite(AlphaComposite.SrcOver.derive(transition));
                graphics.setFont(TITLE_FONT);
                graphics.setColor(new Color(246, 242, 230));
                FontMetrics metrics = graphics.getFontMetrics();
                drawCentred(graphics, "Iniciando...", centre, middle + (metrics.getAscent() - metrics.getDescent()) / 2);
            }
        } finally {
            graphics.dispose();
        }
    }

    private void paintLoading(Graphics2D graphics, int width, int centre, int middle, long elapsed, String status) {
        int spinnerFrame = (int) (elapsed / TimeUnit.MILLISECONDS.toNanos(65) % SPINNER.length);
        for (int i = 0; i < SPINNER.length; i++) {
            double angle = i * Math.PI * 2 / SPINNER.length;
            graphics.setColor(SPINNER[Math.floorMod(i - spinnerFrame, SPINNER.length)]);
            graphics.fillOval(centre + (int) (18 * Math.cos(angle)) - 3,
                middle - 69 + (int) (18 * Math.sin(angle)) - 3, 6, 6);
        }
        graphics.setFont(TITLE_FONT);
        long afterWelcome = elapsed - WELCOME_TIME;
        long slot = afterWelcome < 0 ? -1 : afterWelcome / MESSAGE_TIME;
        long position = slot < 0 ? elapsed : afterWelcome % MESSAGE_TIME;
        long duration = slot < 0 ? WELCOME_TIME : MESSAGE_TIME;
        float visibility = Math.min(1f, (float) (duration - position) / TEXT_FADE);
        if (slot >= 0) visibility = Math.min(visibility, (float) position / TEXT_FADE);
        graphics.setColor(new Color(246, 242, 230, Math.round(visibility * 255)));
        String message = slot < 0 ? WELCOME : slot == 0 ? WAIT : messages[(int) ((slot - 1) % messages.length)];
        drawTitle(graphics, message, centre, middle - 30, Math.max(1, width - 64));

        graphics.setFont(STATUS_FONT);
        graphics.setColor(STATUS);
        drawCentred(graphics, fit(graphics.getFontMetrics(), status, Math.max(1, width - 48)), centre, middle + 69);
    }

    private static void drawTitle(Graphics2D graphics, String message, int centre, int top, int maxWidth) {
        FontMetrics metrics = graphics.getFontMetrics();
        int start = 0;
        int end = 0;
        int next;
        do {
            next = message.indexOf(' ', end + 1);
            if (next < 0) next = message.length();
            if (end > start && metrics.stringWidth(message.substring(start, next)) > maxWidth) {
                top += metrics.getHeight();
                drawCentred(graphics, message.substring(start, end), centre, top);
                start = end + 1;
            }
            end = next;
        } while (end < message.length());
        drawCentred(graphics, message.substring(start), centre, top + metrics.getHeight());
    }

    private static String fit(FontMetrics metrics, String text, int maxWidth) {
        if (metrics.stringWidth(text) <= maxWidth) return text;
        int width = metrics.charWidth('…');
        int end = 0;
        while (end < text.length()) {
            int codePoint = text.codePointAt(end);
            width += metrics.charWidth(codePoint);
            if (width > maxWidth) break;
            end += Character.charCount(codePoint);
        }
        return text.substring(0, end) + '…';
    }

    private static void drawCentred(Graphics2D graphics, String text, int centre, int y) {
        graphics.drawString(text, centre - graphics.getFontMetrics().stringWidth(text) / 2, y);
    }

    private void present(int framebufferWidth, int framebufferHeight, int width, int height, float alpha, boolean repaint) {
        int program = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int drawFramebuffer = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int unpackBuffer = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        int activeTexture = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        int matrixMode = GL11.glGetInteger(GL11.GL_MATRIX_MODE);
        GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_CURRENT_BIT
            | GL11.GL_TEXTURE_BIT | GL11.GL_VIEWPORT_BIT | GL11.GL_POLYGON_BIT);
        GL11.glPushClientAttrib(GL11.GL_CLIENT_PIXEL_STORE_BIT);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        GL11.glMatrixMode(GL11.GL_PROJECTION);
        GL11.glPushMatrix();
        GL11.glMatrixMode(GL11.GL_MODELVIEW);
        GL11.glPushMatrix();
        GL11.glMatrixMode(GL11.GL_TEXTURE);
        GL11.glPushMatrix();
        try {
            GL20.glUseProgram(0);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, 0);
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
            GL11.glDrawBuffer(GL11.GL_BACK);
            GL11.glViewport(0, 0, framebufferWidth, framebufferHeight);
            GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL11.glDisable(GL11.GL_STENCIL_TEST);
            GL11.glDisable(GL11.GL_ALPHA_TEST);
            GL11.glDisable(GL11.GL_COLOR_LOGIC_OP);
            GL11.glDisable(GL11.GL_CULL_FACE);
            GL11.glDisable(GL11.GL_LIGHTING);
            GL11.glDisable(GL11.GL_FOG);
            GL11.glPolygonMode(GL11.GL_FRONT_AND_BACK, GL11.GL_FILL);
            GL11.glEnable(GL11.GL_BLEND);
            GL20.glBlendEquationSeparate(GL14.GL_FUNC_ADD, GL14.GL_FUNC_ADD);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
            GL11.glColorMask(true, true, true, true);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SWAP_BYTES, GL11.GL_FALSE);
            GL11.glLoadIdentity();
            GL11.glMatrixMode(GL11.GL_PROJECTION);
            GL11.glLoadIdentity();
            GL11.glOrtho(0, framebufferWidth, framebufferHeight, 0, -1, 1);
            GL11.glMatrixMode(GL11.GL_MODELVIEW);
            GL11.glLoadIdentity();
            int left = (framebufferWidth - width) / 2;
            int top = (framebufferHeight - height) / 2;
            int right = left + width;
            int bottom = top + height;
            GL11.glDisable(GL11.GL_TEXTURE_2D);
            GL11.glColor4f(BACKGROUND.getRed() / 255f, BACKGROUND.getGreen() / 255f, BACKGROUND.getBlue() / 255f, alpha);
            GL11.glBegin(GL11.GL_QUADS);
            rectangle(0, 0, framebufferWidth, top);
            rectangle(0, top, left, bottom);
            rectangle(right, top, framebufferWidth, bottom);
            rectangle(0, bottom, framebufferWidth, framebufferHeight);
            GL11.glEnd();

            if (repaint) upload(width, height);
            else GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
            GL11.glEnable(GL11.GL_TEXTURE_2D);
            GL11.glTexEnvi(GL11.GL_TEXTURE_ENV, GL11.GL_TEXTURE_ENV_MODE, GL11.GL_MODULATE);
            GL11.glColor4f(1f, 1f, 1f, alpha);
            GL11.glBegin(GL11.GL_TRIANGLE_STRIP);
            GL11.glTexCoord2f(0f, 0f);
            GL11.glVertex2i(left, top);
            GL11.glTexCoord2f(1f, 0f);
            GL11.glVertex2i(right, top);
            GL11.glTexCoord2f(0f, 1f);
            GL11.glVertex2i(left, bottom);
            GL11.glTexCoord2f(1f, 1f);
            GL11.glVertex2i(right, bottom);
            GL11.glEnd();
        } finally {
            GL11.glPopMatrix();
            GL11.glMatrixMode(GL11.GL_PROJECTION);
            GL11.glPopMatrix();
            GL11.glMatrixMode(GL11.GL_TEXTURE);
            GL11.glPopMatrix();
            GL11.glMatrixMode(matrixMode);
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, unpackBuffer);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, drawFramebuffer);
            GL20.glUseProgram(program);
            GL11.glPopClientAttrib();
            GL11.glPopAttrib();
            GL13.glActiveTexture(activeTexture);
        }
    }

    private static void rectangle(int left, int top, int right, int bottom) {
        GL11.glVertex2i(left, top);
        GL11.glVertex2i(right, top);
        GL11.glVertex2i(right, bottom);
        GL11.glVertex2i(left, bottom);
    }

    private void upload(int width, int height) {
        if (texture == 0) {
            texture = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        } else {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
        }
        if (textureWidth != width || textureHeight != height) {
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, width, height, 0,
                GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, pixels);
            textureWidth = width;
            textureHeight = height;
        } else {
            GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, width, height,
                GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, pixels);
        }
    }

    void close() {
        if (texture != 0) GL11.glDeleteTextures(texture);
    }
}
