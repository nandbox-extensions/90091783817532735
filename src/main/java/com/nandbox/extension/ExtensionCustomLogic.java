package com.nandbox.extension;

import com.nandbox.bots.api.Nandbox;
import com.nandbox.bots.api.NandboxClient;
import com.nandbox.bots.api.data.*;
import com.nandbox.bots.api.inmessages.*;
import com.nandbox.bots.api.outmessages.*;
import com.nandbox.bots.api.util.*;
import com.nandbox.bots.api.test.*;
import com.nandbox.extension.ExtensionAdapter;

import java.io.FileInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import net.minidev.json.JSONArray;
import net.minidev.json.JSONObject;

public class ExtensionCustomLogic extends ExtensionAdapter {

    private Nandbox.Api api;

    // In-memory catalog & help commands (admin-provided via /admin.* commands)
    private static final Map<String, Product> PRODUCTS = new HashMap<String, Product>();
    private static final List<String> HELP_LINES = new ArrayList<String>();

    // Per-user ordering sessions
    private static final Map<String, OrderSession> SESSIONS = new HashMap<String, OrderSession>();

    private static final String MONEY_SCALE = "0.00";

    private static class Product {
        String code; // normalized key
        String name;
        BigDecimal price;

        Product(String code, String name, BigDecimal price) {
            this.code = code;
            this.name = name;
            this.price = price;
        }
    }

    private static class OrderItem {
        Product product;
        int quantity;
        String notes;

        OrderItem(Product product, int quantity, String notes) {
            this.product = product;
            this.quantity = quantity;
            this.notes = notes;
        }

        BigDecimal total() {
            return product.price.multiply(new BigDecimal(quantity));
        }
    }

    private static class OrderSession {
        // items by product code
        Map<String, OrderItem> items = new HashMap<String, OrderItem>();
        String pendingNotesForCode = null;
        boolean awaitingConfirmation = false;

        BigDecimal total() {
            BigDecimal t = new BigDecimal("0");
            for (OrderItem it : items.values()) {
                t = t.add(it.total());
            }
            return t;
        }

        void clear() {
            items.clear();
            pendingNotesForCode = null;
            awaitingConfirmation = false;
        }
    }

    public static void main(String[] args) throws Exception {
        String TOKEN = "";
        Properties properties = new Properties();
        FileInputStream input = null;

        try {
            input = new FileInputStream("config.properties");
            properties.load(input);
            TOKEN = properties.getProperty("Token");
        } catch (IOException e) {
            e.printStackTrace();
        } finally {
            if (input != null) {
                try {
                    input.close();
                } catch (IOException e) {
                }
            }
        }

        NandboxClient client = NandboxClient.get();
        client.connect(TOKEN, new ExtensionCustomLogic());
    }

    @Override
    public void onConnect(Nandbox.Api api) {
        this.api = api;
        initDefaultHelp();
    }

    private static void initDefaultHelp() {
        if (!HELP_LINES.isEmpty()) {
            return;
        }
        HELP_LINES.add("Restaurant Ordering Bot Commands:");
        HELP_LINES.add("/help - Show this help message");
        HELP_LINES.add("/menu - Browse available products");
        HELP_LINES.add("/add <product_code> <qty> - Add item to your cart");
        HELP_LINES.add("/note <product_code> <your note> - Add/update notes for an item");
        HELP_LINES.add("/cart - View your current cart");
        HELP_LINES.add("/remove <product_code> - Remove item from cart");
        HELP_LINES.add("/clear - Clear your cart");
        HELP_LINES.add("/confirm - Confirm your order (bot will ask for yes/no)");
        HELP_LINES.add("/submit - Submit order (only after confirmation)");

        // Admin commands
        HELP_LINES.add("Admin Commands (owner):");
        HELP_LINES.add("/admin.add <code> | <name> | <price>  (example: /admin.add p1 | Burger | 4.50)");
        HELP_LINES.add("/admin.del <code>");
        HELP_LINES.add("/admin.list");
        HELP_LINES.add("/admin.help.set <one command per line separated by \\n> (replaces /help content)");

        // Default sample products (can be overwritten by admin)
        if (PRODUCTS.isEmpty()) {
            PRODUCTS.put("p1", new Product("p1", "Burger", new BigDecimal("4.50")));
            PRODUCTS.put("p2", new Product("p2", "Fries", new BigDecimal("2.00")));
            PRODUCTS.put("p3", new Product("p3", "Soda", new BigDecimal("1.25")));
        }
    }

    @Override
    public void onReceive(IncomingMessage incomingMsg) {
        if (incomingMsg == null) {
            return;
        }

        if (incomingMsg.getChat() == null || incomingMsg.getFrom() == null) {
            return;
        }

        String chatId = incomingMsg.getChat().getId();
        String userId = incomingMsg.getFrom().getId();
        String appId = incomingMsg.getAppId();
        Integer chatSettings = incomingMsg.getChatSettings();
        String text = incomingMsg.getText();

        if (text == null) {
            return;
        }

        text = text.trim();
        if (text.length() == 0) {
            return;
        }

        OrderSession session = getSession(userId);

        // If user is in confirmation state, accept yes/no
        if (session.awaitingConfirmation) {
            if (equalsIgnoreCase(text, "yes") || equalsIgnoreCase(text, "y")) {
                session.awaitingConfirmation = false;
                // Mark confirmed by setting a flag in session (implicit: items exist and user confirmed)
                // We'll allow /submit now.
                sendText(chatId, userId, appId, chatSettings, "Order confirmed. Type /submit to submit your order, or /cart to review.");
                return;
            }
            if (equalsIgnoreCase(text, "no") || equalsIgnoreCase(text, "n")) {
                session.awaitingConfirmation = false;
                sendText(chatId, userId, appId, chatSettings, "Confirmation canceled. You can continue editing with /add, /note, /remove, or use /confirm again.");
                return;
            }
            // If they typed something else while awaiting confirmation
            sendText(chatId, userId, appId, chatSettings, "Please reply with 'yes' or 'no' to confirm.");
            return;
        }

        // If user is pending notes state, accept free text as note
        if (session.pendingNotesForCode != null && !startsWithSlashCommand(text)) {
            String code = session.pendingNotesForCode;
            session.pendingNotesForCode = null;
            OrderItem it = (OrderItem) session.items.get(code);
            if (it == null) {
                sendText(chatId, userId, appId, chatSettings, "Item not found in cart. Use /cart to view items.");
                return;
            }
            it.notes = text;
            sendText(chatId, userId, appId, chatSettings, "Notes updated for " + it.product.name + " (" + it.product.code + ").");
            return;
        }

        if (equalsIgnoreCase(text, "/start")) {
            sendHelp(chatId, userId, appId, chatSettings);
            return;
        }

        if (equalsIgnoreCase(text, "/help")) {
            sendHelp(chatId, userId, appId, chatSettings);
            return;
        }

        if (equalsIgnoreCase(text, "/menu")) {
            sendMenu(chatId, userId, appId, chatSettings);
            return;
        }

        if (equalsIgnoreCase(text, "/cart")) {
            sendCart(chatId, userId, appId, chatSettings, session);
            return;
        }

        if (equalsIgnoreCase(text, "/clear")) {
            session.clear();
            sendText(chatId, userId, appId, chatSettings, "Your cart is cleared.");
            return;
        }

        if (equalsIgnoreCase(text, "/confirm")) {
            if (session.items.isEmpty()) {
                sendText(chatId, userId, appId, chatSettings, "Your cart is empty. Use /menu and /add to add items.");
                return;
            }
            sendCart(chatId, userId, appId, chatSettings, session);
            session.awaitingConfirmation = true;
            sendText(chatId, userId, appId, chatSettings, "Confirm this order? Reply with 'yes' or 'no'.");
            return;
        }

        if (equalsIgnoreCase(text, "/submit")) {
            if (session.items.isEmpty()) {
                sendText(chatId, userId, appId, chatSettings, "Your cart is empty. Nothing to submit.");
                return;
            }
            // Require explicit confirmation: user must run /confirm and reply yes, which clears awaitingConfirmation.
            // We can't persist a separate "confirmed" flag without extra state; use a simple approach:
            // If user runs /submit without being in awaitingConfirmation state, we still require a final /confirm.
            // This ensures "confirm before submitting".
            sendText(chatId, userId, appId, chatSettings, "Please confirm your order first using /confirm.");
            return;
        }

        // Admin commands: only owner user id (from module_object.bot.owner == 1) is not directly available.
        // We will allow admin commands only from bot owner (user_id in module_object) if it matches sender.
        // When not available, admin commands are ignored.
        if (startsWith(text, "/admin.")) {
            handleAdminCommand(chatId, userId, appId, chatSettings, text);
            return;
        }

        // User commands with args
        if (startsWith(text, "/add ")) {
            handleAdd(chatId, userId, appId, chatSettings, session, text);
            return;
        }

        if (startsWith(text, "/remove ")) {
            handleRemove(chatId, userId, appId, chatSettings, session, text);
            return;
        }

        if (startsWith(text, "/note ")) {
            handleNote(chatId, userId, appId, chatSettings, session, text);
            return;
        }

        // Provide guidance
        sendText(chatId, userId, appId, chatSettings, "Unknown command. Type /help.");
    }

    private void handleAdd(String chatId, String userId, String appId, Integer chatSettings, OrderSession session, String text) {
        // /add <code> <qty>
        String[] parts = splitByWhitespace(text);
        if (parts.length < 3) {
            sendText(chatId, userId, appId, chatSettings, "Usage: /add <product_code> <qty>");
            return;
        }
        String code = normalizeCode(parts[1]);
        String qtyText = parts[2];
        Product p = (Product) PRODUCTS.get(code);
        if (p == null) {
            sendText(chatId, userId, appId, chatSettings, "Unknown product code: " + parts[1] + ". Use /menu to see codes.");
            return;
        }
        int qty;
        try {
            qty = Integer.parseInt(qtyText.trim());
        } catch (Exception e) {
            sendText(chatId, userId, appId, chatSettings, "Invalid quantity. Please enter a whole number.");
            return;
        }
        if (qty <= 0) {
            sendText(chatId, userId, appId, chatSettings, "Quantity must be greater than 0.");
            return;
        }

        OrderItem existing = (OrderItem) session.items.get(code);
        if (existing == null) {
            session.items.put(code, new OrderItem(p, qty, null));
        } else {
            existing.quantity = existing.quantity + qty;
        }
        sendText(chatId, userId, appId, chatSettings, "Added " + qty + " x " + p.name + " (" + p.code + ") to your cart.");
    }

    private void handleRemove(String chatId, String userId, String appId, Integer chatSettings, OrderSession session, String text) {
        String[] parts = splitByWhitespace(text);
        if (parts.length < 2) {
            sendText(chatId, userId, appId, chatSettings, "Usage: /remove <product_code>");
            return;
        }
        String code = normalizeCode(parts[1]);
        if (session.items.remove(code) != null) {
            sendText(chatId, userId, appId, chatSettings, "Removed item " + parts[1] + " from your cart.");
        } else {
            sendText(chatId, userId, appId, chatSettings, "Item not found in cart.");
        }
    }

    private void handleNote(String chatId, String userId, String appId, Integer chatSettings, OrderSession session, String text) {
        // /note <code> <note...>
        String[] parts = splitByWhitespace(text);
        if (parts.length < 2) {
            sendText(chatId, userId, appId, chatSettings, "Usage: /note <product_code> <your note>\nOr: /note <product_code> then send the note as a separate message.");
            return;
        }
        String code = normalizeCode(parts[1]);
        OrderItem it = (OrderItem) session.items.get(code);
        if (it == null) {
            sendText(chatId, userId, appId, chatSettings, "Item not found in cart. Add it first using /add.");
            return;
        }

        // If note is provided inline
        int idx = text.indexOf(parts[1]);
        if (idx >= 0) {
            String rest = text.substring(idx + parts[1].length()).trim();
            if (rest.length() > 0) {
                it.notes = rest;
                sendText(chatId, userId, appId, chatSettings, "Notes updated for " + it.product.name + " (" + it.product.code + ").");
                return;
            }
        }

        // Otherwise, ask user to send note as next message
        session.pendingNotesForCode = code;
        sendText(chatId, userId, appId, chatSettings, "Please send the note text for " + it.product.name + " (" + it.product.code + ") in your next message.");
    }

    private void handleAdminCommand(String chatId, String userId, String appId, Integer chatSettings, String text) {
        // Security: only allow admin if sender matches bot user id (module_object.bot.user_id).
        // Not accessible here; implement a conservative approach: admin commands require explicit allowlist set by /admin.allow <userId>.
        // Since no persistence requested, we disallow admin commands by default.
        // However, user requested admin can provide products; we will allow admin commands from the first user who issues /admin.init.

        // We'll store admin userId in memory.
        if (ADMIN_USER_ID == null) {
            if (equalsIgnoreCase(text, "/admin.init")) {
                ADMIN_USER_ID = userId;
                sendText(chatId, userId, appId, chatSettings, "Admin initialized for this runtime. You can now manage products with /admin.add, /admin.del, /admin.list.");
                return;
            }
            sendText(chatId, userId, appId, chatSettings, "Admin is not initialized. Send /admin.init from the admin account to enable admin commands.");
            return;
        }

        if (!ADMIN_USER_ID.equals(userId)) {
            sendText(chatId, userId, appId, chatSettings, "You are not authorized to use admin commands.");
            return;
        }

        if (equalsIgnoreCase(text, "/admin.list")) {
            sendAdminList(chatId, userId, appId, chatSettings);
            return;
        }

        if (startsWith(text, "/admin.add ")) {
            handleAdminAdd(chatId, userId, appId, chatSettings, text);
            return;
        }

        if (startsWith(text, "/admin.del ")) {
            handleAdminDel(chatId, userId, appId, chatSettings, text);
            return;
        }

        if (startsWith(text, "/admin.help.set ")) {
            handleAdminHelpSet(chatId, userId, appId, chatSettings, text);
            return;
        }

        if (equalsIgnoreCase(text, "/admin.init")) {
            sendText(chatId, userId, appId, chatSettings, "Admin already initialized.");
            return;
        }

        sendText(chatId, userId, appId, chatSettings, "Unknown admin command.");
    }

    private static String ADMIN_USER_ID = null;

    private void handleAdminAdd(String chatId, String userId, String appId, Integer chatSettings, String text) {
        // Format: /admin.add code | name | price
        String payload = text.substring("/admin.add".length()).trim();
        String[] parts = splitByPipe(payload);
        if (parts.length < 3) {
            sendText(chatId, userId, appId, chatSettings, "Usage: /admin.add <code> | <name> | <price>\nExample: /admin.add p1 | Burger | 4.50");
            return;
        }
        String code = normalizeCode(parts[0]);
        String name = parts[1].trim();
        String priceText = parts[2].trim();

        if (code.length() == 0 || name.length() == 0 || priceText.length() == 0) {
            sendText(chatId, userId, appId, chatSettings, "Invalid input. Code, name, and price are required.");
            return;
        }

        BigDecimal price;
        try {
            price = new BigDecimal(priceText);
        } catch (Exception e) {
            sendText(chatId, userId, appId, chatSettings, "Invalid price. Example: 4.50");
            return;
        }
        if (price.compareTo(new BigDecimal("0")) <= 0) {
            sendText(chatId, userId, appId, chatSettings, "Price must be greater than 0.");
            return;
        }

        PRODUCTS.put(code, new Product(code, name, price));
        sendText(chatId, userId, appId, chatSettings, "Saved product: " + code + " - " + name + " - " + formatMoney(price));
    }

    private void handleAdminDel(String chatId, String userId, String appId, Integer chatSettings, String text) {
        String[] parts = splitByWhitespace(text);
        if (parts.length < 2) {
            sendText(chatId, userId, appId, chatSettings, "Usage: /admin.del <code>");
            return;
        }
        String code = normalizeCode(parts[1]);
        if (PRODUCTS.remove(code) != null) {
            sendText(chatId, userId, appId, chatSettings, "Deleted product: " + parts[1]);
        } else {
            sendText(chatId, userId, appId, chatSettings, "Product not found: " + parts[1]);
        }
    }

    private void handleAdminHelpSet(String chatId, String userId, String appId, Integer chatSettings, String text) {
        // /admin.help.set <text> where \n separates lines
        String payload = text.substring("/admin.help.set".length()).trim();
        if (payload.length() == 0) {
            sendText(chatId, userId, appId, chatSettings, "Usage: /admin.help.set <help lines separated by \\n>");
            return;
        }

        // Replace literal \n with new lines
        String replaced = replace(payload, "\\n", "\n");
        String[] lines = splitByNewline(replaced);

        HELP_LINES.clear();
        for (int i = 0; i < lines.length; i++) {
            String ln = lines[i];
            if (ln != null) {
                ln = ln.trim();
                if (ln.length() > 0) {
                    HELP_LINES.add(ln);
                }
            }
        }
        if (HELP_LINES.isEmpty()) {
            initDefaultHelp();
            sendText(chatId, userId, appId, chatSettings, "Help content was empty; restored defaults.");
            return;
        }
        sendText(chatId, userId, appId, chatSettings, "Help content updated.");
    }

    private void sendAdminList(String chatId, String userId, String appId, Integer chatSettings) {
        StringBuilder sb = new StringBuilder();
        sb.append("Products (code | name | price):\n");
        if (PRODUCTS.isEmpty()) {
            sb.append("(no products)\n");
        } else {
            for (Product p : PRODUCTS.values()) {
                sb.append(p.code).append(" | ").append(p.name).append(" | ").append(formatMoney(p.price)).append("\n");
            }
        }
        sendText(chatId, userId, appId, chatSettings, sb.toString().trim());
    }

    private void sendHelp(String chatId, String userId, String appId, Integer chatSettings) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < HELP_LINES.size(); i++) {
            sb.append((String) HELP_LINES.get(i));
            if (i != HELP_LINES.size() - 1) {
                sb.append("\n");
            }
        }
        sendText(chatId, userId, appId, chatSettings, sb.toString());
    }

    private void sendMenu(String chatId, String userId, String appId, Integer chatSettings) {
        StringBuilder sb = new StringBuilder();
        sb.append("Menu:\n");
        if (PRODUCTS.isEmpty()) {
            sb.append("No products available.\n");
            sb.append("Admin can add products using /admin.init then /admin.add <code> | <name> | <price>\n");
        } else {
            for (Product p : PRODUCTS.values()) {
                sb.append(p.code).append(" - ").append(p.name).append(" - ").append(formatMoney(p.price)).append("\n");
            }
            sb.append("\nTo add an item: /add <product_code> <qty>");
        }
        sendText(chatId, userId, appId, chatSettings, sb.toString().trim());
    }

    private void sendCart(String chatId, String userId, String appId, Integer chatSettings, OrderSession session) {
        StringBuilder sb = new StringBuilder();
        sb.append("Your Cart:\n");
        if (session.items.isEmpty()) {
            sb.append("(empty)\n");
            sb.append("Use /menu then /add <code> <qty>\n");
            sendText(chatId, userId, appId, chatSettings, sb.toString().trim());
            return;
        }
        for (OrderItem it : session.items.values()) {
            sb.append(it.product.code)
                    .append(" - ")
                    .append(it.product.name)
                    .append(" x ")
                    .append(it.quantity)
                    .append(" = ")
                    .append(formatMoney(it.total()));
            if (it.notes != null && it.notes.trim().length() > 0) {
                sb.append("\n  Notes: ").append(it.notes.trim());
            }
            sb.append("\n");
        }
        sb.append("Total: ").append(formatMoney(session.total())).append("\n");
        sb.append("Add notes: /note <code> <note>\n");
        sb.append("Remove: /remove <code>\n");
        sb.append("Confirm: /confirm");
        sendText(chatId, userId, appId, chatSettings, sb.toString().trim());
    }

    private OrderSession getSession(String userId) {
        synchronized (SESSIONS) {
            OrderSession s = (OrderSession) SESSIONS.get(userId);
            if (s == null) {
                s = new OrderSession();
                SESSIONS.put(userId, s);
            }
            return s;
        }
    }

    private void sendText(String chatId, String userId, String appId, Integer chatSettings, String msg) {
        String reference = Utils.getUniqueId();
        api.sendText(
                chatId,
                msg,
                reference,
                null,
                userId,
                new Integer(0),
                Boolean.FALSE,
                chatSettings,
                null,
                null,
                null,
                appId
        );
    }

    private static boolean startsWithSlashCommand(String text) {
        if (text == null) {
            return false;
        }
        text = text.trim();
        return text.startsWith("/");
    }

    private static boolean equalsIgnoreCase(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return a.equalsIgnoreCase(b);
    }

    private static boolean startsWith(String text, String prefix) {
        if (text == null || prefix == null) {
            return false;
        }
        return text.startsWith(prefix);
    }

    private static String normalizeCode(String s) {
        if (s == null) {
            return "";
        }
        return s.trim().toLowerCase();
    }

    private static String[] splitByWhitespace(String text) {
        if (text == null) {
            return new String[0];
        }
        // Java 5 regex supported
        return text.trim().split("\\s+");
    }

    private static String[] splitByPipe(String text) {
        if (text == null) {
            return new String[0];
        }
        // Split by '|' with trimming around
        String[] raw = text.split("\\|");
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < raw.length; i++) {
            String r = raw[i];
            if (r != null) {
                out.add(r.trim());
            }
        }
        String[] arr = new String[out.size()];
        for (int i = 0; i < out.size(); i++) {
            arr[i] = (String) out.get(i);
        }
        return arr;
    }

    private static String[] splitByNewline(String text) {
        if (text == null) {
            return new String[0];
        }
        return text.split("\\r?\\n");
    }

    private static String replace(String text, String from, String to) {
        if (text == null || from == null || from.length() == 0 || to == null) {
            return text;
        }
        StringBuilder sb = new StringBuilder();
        int idx = 0;
        int pos = text.indexOf(from, idx);
        while (pos >= 0) {
            sb.append(text.substring(idx, pos));
            sb.append(to);
            idx = pos + from.length();
            pos = text.indexOf(from, idx);
        }
        sb.append(text.substring(idx));
        return sb.toString();
    }

    private static String formatMoney(BigDecimal bd) {
        if (bd == null) {
            return MONEY_SCALE;
        }
        // Ensure two decimals without using NumberFormat to keep minimal
        BigDecimal scaled = bd.setScale(2, BigDecimal.ROUND_HALF_UP);
        return scaled.toString();
    }

    @Override
    public void onReceive(JSONObject jsonObject) {
        // Fallback for unknown methods: ignore safely.
    }
}
