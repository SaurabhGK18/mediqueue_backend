package web;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import auth.AuthService;
import db.DatabaseConnection;
import org.bson.Document;
import service.AppointmentService;
import service.QueueService;

import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * JSON API server for the Mediqueu React frontend.
 *
 * This server exposes clean JSON endpoints that match `mediqueu-design/src/lib/api.ts`
 * while reusing the existing Java backend services and MongoDB models.
 *
 * Base URL (recommended for frontend):
 *   VITE_API_BASE_URL=http://localhost:9090
 */
public class ApiServer {

    private final HttpServer server;
    private final AuthService authService;
    private final AppointmentService appointmentService;
    private final QueueService queueService;
    private final DatabaseConnection db;

    private ApiServer(int port) throws IOException {
        this.server = HttpServer.create(new InetSocketAddress(port), 0);
        this.authService = new AuthService();
        this.appointmentService = new AppointmentService();
        this.queueService = new QueueService();
        this.db = DatabaseConnection.getInstance();

        // Simple status endpoint used by main.tsx
        server.createContext("/api/status", this::handleStatus);

        // Auth endpoints
        server.createContext("/user_login", this::handleUserLogin);
        server.createContext("/admin_login", this::handleAdminLogin);
        server.createContext("/user_register", this::handleUserRegister);

        // Reference data
        server.createContext("/get-hospitals", this::handleGetHospitals);
        server.createContext("/get-specialities", this::handleGetSpecialities);
        server.createContext("/get-doctors", this::handleGetDoctors);
        server.createContext("/get-slots", this::handleGetSlots);

        // Appointments (patient)
        server.createContext("/appointment", this::handleCreateAppointment);
        server.createContext("/user_app", this::handleUserAppointments);

        // Dashboards
        server.createContext("/admin/", this::handleAdminDashboard);
        server.createContext("/doctor/", this::handleDoctorDashboard);

        // Admin/doctor actions
        server.createContext("/admin/appointment", this::handleAppointmentStatus);
    }

    public void start() {
        server.start();
        System.out.println("API Server started on http://localhost:9090");
    }

    /**
     * Convenience static method used from Main.
     */
    public static void startApiServer() throws IOException {
        ApiServer apiServer = new ApiServer(9090);
        apiServer.start();
    }

    // ===== Core handlers =====

    private void handleStatus(HttpExchange exchange) throws IOException {
        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            handleCorsPreflight(exchange);
            return;
        }

        String json = "{\"status\":\"Backend connected\"}";
        sendJson(exchange, 200, json);
    }

    private void handleUserLogin(HttpExchange exchange) throws IOException {
        if (isOptions(exchange)) {
            handleCorsPreflight(exchange);
            return;
        }
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendMethodNotAllowed(exchange);
            return;
        }

        String body = readRequestBody(exchange);
        String email = extractJsonValue(body, "email");
        String password = extractJsonValue(body, "password");

        if (email == null || password == null) {
            sendJson(exchange, 400, "{\"error\":\"Missing email or password\"}");
            return;
        }

        String sessionId = authService.userLogin(email, password);
        if (sessionId == null) {
            sendJson(exchange, 401, "{\"error\":\"Invalid email or password. Please try again.\"}");
            return;
        }

        // Determine high-level role for frontend routing
        String role;
        String lower = email.toLowerCase();
        if (lower.contains("doctor")) {
            role = "DOCTOR";
        } else {
            role = "PATIENT";
        }

        Document userDoc = new Document("id", email)
                .append("name", email)
                .append("email", email);
        Document resp = new Document("token", sessionId)
                .append("role", role)
                .append("user", userDoc);

        sendJson(exchange, 200, resp.toJson());
    }

    private void handleAdminLogin(HttpExchange exchange) throws IOException {
        if (isOptions(exchange)) {
            handleCorsPreflight(exchange);
            return;
        }
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendMethodNotAllowed(exchange);
            return;
        }

        String body = readRequestBody(exchange);
        String email = extractJsonValue(body, "email");
        String password = extractJsonValue(body, "password");

        if (email == null || password == null) {
            sendJson(exchange, 400, "{\"error\":\"Missing email or password\"}");
            return;
        }

        String sessionId = authService.adminLogin(email, password);
        if (sessionId == null) {
            sendJson(exchange, 401, "{\"error\":\"Invalid email or password. Please try again.\"}");
            return;
        }

        Document userDoc = new Document("id", email)
                .append("name", email)
                .append("email", email);
        Document resp = new Document("token", sessionId)
                .append("role", "ADMIN")
                .append("user", userDoc);

        sendJson(exchange, 200, resp.toJson());
    }

    private void handleUserRegister(HttpExchange exchange) throws IOException {
        if (isOptions(exchange)) {
            handleCorsPreflight(exchange);
            return;
        }
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendMethodNotAllowed(exchange);
            return;
        }

        String body = readRequestBody(exchange);
        String name = extractJsonValue(body, "name");
        String email = extractJsonValue(body, "email");
        String phone = extractJsonValue(body, "phone");
        String password = extractJsonValue(body, "password");

        if (name == null || email == null || phone == null || password == null) {
            sendJson(exchange, 400, "{\"error\":\"Missing required fields\"}");
            return;
        }

        boolean success = authService.registerUser(name, email, email, phone, password);
        if (!success) {
            sendJson(exchange, 400, "{\"error\":\"Username or email already exists\"}");
            return;
        }

        sendJson(exchange, 200, "{\"message\":\"Registration successful\"}");
    }

    private void handleGetHospitals(HttpExchange exchange) throws IOException {
        if (isOptions(exchange)) {
            handleCorsPreflight(exchange);
            return;
        }
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendMethodNotAllowed(exchange);
            return;
        }

        List<String> hospitals = appointmentService.getAllHospitals();
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < hospitals.size(); i++) {
            if (i > 0) json.append(",");
            String name = hospitals.get(i);
            String id = name; // use name as stable id
            json.append("{\"id\":\"")
                .append(escapeJson(id))
                .append("\",\"name\":\"")
                .append(escapeJson(name))
                .append("\"}");
        }
        json.append("]");

        sendJson(exchange, 200, json.toString());
    }

    private void handleGetSpecialities(HttpExchange exchange) throws IOException {
        if (isOptions(exchange)) {
            handleCorsPreflight(exchange);
            return;
        }
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendMethodNotAllowed(exchange);
            return;
        }

        // Core specialities used in backend sample data
        String[] specs = new String[]{
                "General Medicine",
                "Cardiology",
                "Orthopedics",
                "Pediatrics",
                "Neurology"
        };

        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < specs.length; i++) {
            if (i > 0) json.append(",");
            String name = specs[i];
            json.append("{\"id\":\"")
                .append(escapeJson(name))
                .append("\",\"name\":\"")
                .append(escapeJson(name))
                .append("\"}");
        }
        json.append("]");

        sendJson(exchange, 200, json.toString());
    }

    private void handleGetDoctors(HttpExchange exchange) throws IOException {
        if (isOptions(exchange)) {
            handleCorsPreflight(exchange);
            return;
        }
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendMethodNotAllowed(exchange);
            return;
        }

        Map<String, String> params = parseQueryString(exchange.getRequestURI().getQuery());
        String hospital = params.get("hospital");
        String speciality = params.get("speciality");

        if (hospital == null || speciality == null) {
            sendJson(exchange, 400, "{\"error\":\"Missing hospital or speciality\"}");
            return;
        }

        List<String> doctorNames = appointmentService.getDoctorsByHospitalAndSpeciality(hospital.trim(), speciality.trim());

        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < doctorNames.size(); i++) {
            if (i > 0) json.append(",");
            String name = doctorNames.get(i);
            json.append("{\"id\":\"")
                .append(escapeJson(name))
                .append("\",\"name\":\"")
                .append(escapeJson(name))
                .append("\",\"speciality\":\"")
                .append(escapeJson(speciality))
                .append("\",\"hospital\":\"")
                .append(escapeJson(hospital))
                .append("\"}");
        }
        json.append("]");

        sendJson(exchange, 200, json.toString());
    }

    private void handleGetSlots(HttpExchange exchange) throws IOException {
        if (isOptions(exchange)) {
            handleCorsPreflight(exchange);
            return;
        }
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendMethodNotAllowed(exchange);
            return;
        }

        Map<String, String> params = parseQueryString(exchange.getRequestURI().getQuery());
        String doctorName = params.get("doctor");
        String date = params.get("date");

        if (doctorName == null || date == null) {
            sendJson(exchange, 400, "{\"error\":\"Missing doctor or date\"}");
            return;
        }

        String hospitalName = null;
        String speciality = null;

        if (db.isConnected() && db.doctorsCollection != null) {
            MongoCollection<Document> doctorsCollection = db.doctorsCollection;
            Document query = new Document("name", doctorName);
            Document doc = doctorsCollection.find(query).first();
            if (doc != null) {
                hospitalName = doc.getString("hospital_name");
                speciality = doc.getString("specialization");
            }
        }

        // Fallbacks if we couldn't resolve doctor details
        if (hospitalName == null) {
            hospitalName = "City Hospital";
        }
        if (speciality == null) {
            speciality = "General Medicine";
        }

        // Time slots aligned with UI labels
        String[] slots = new String[]{
                "09:00 AM - 10:00 AM",
                "10:00 AM - 11:00 AM",
                "11:00 AM - 12:00 PM",
                "12:00 PM - 01:00 PM",
                "02:00 PM - 03:00 PM",
                "03:00 PM - 04:00 PM",
                "04:00 PM - 05:00 PM",
                "05:00 PM - 06:00 PM"
        };

        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < slots.length; i++) {
            if (i > 0) json.append(",");
            String slotLabel = slots[i];

            // Use underlying queue logic; treat slot string itself as identifier
            boolean isFull = queueService.checkAndAllocateTimeSlot(
                    date, slotLabel, hospitalName, speciality
            );

            json.append("{\"slot\":\"")
                .append(escapeJson(slotLabel))
                .append("\",\"available\":")
                .append(isFull ? "false" : "true")
                .append("}");
        }
        json.append("]");

        sendJson(exchange, 200, json.toString());
    }

    private void handleCreateAppointment(HttpExchange exchange) throws IOException {
        if (isOptions(exchange)) {
            handleCorsPreflight(exchange);
            return;
        }
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendMethodNotAllowed(exchange);
            return;
        }

        String token = getBearerToken(exchange);
        AuthService.SessionData session = authService.validateSession(token, "user");
        if (session == null) {
            sendJson(exchange, 401, "{\"error\":\"Unauthorized\"}");
            return;
        }

        String body = readRequestBody(exchange);
        String hospital = extractJsonValue(body, "hospital");
        String speciality = extractJsonValue(body, "speciality");
        String doctor = extractJsonValue(body, "doctor");
        String date = extractJsonValue(body, "date");
        String timeSlot = extractJsonValue(body, "timeSlot");

        if (hospital == null || speciality == null || doctor == null || date == null || timeSlot == null) {
            sendJson(exchange, 400, "{\"error\":\"Missing required appointment fields\"}");
            return;
        }

        // For now, use username as name/email; frontend UI doesn't yet collect full details
        String username = session.username;
        String name = username;
        String email = username;
        String phone = "";
        String address = "";
        String diseaseDescription = "";

        AppointmentService.AppointmentResult result = appointmentService.bookAppointment(
                name, username, phone, email, address,
                date, timeSlot, speciality, diseaseDescription, hospital, doctor
        );

        if (!result.success) {
            String msg = result.message != null ? escapeJson(result.message) : "Failed to book appointment";
            sendJson(exchange, 400, "{\"error\":\"" + msg + "\"}");
            return;
        }

        // Build API response object
        Document resp = new Document("id", result.appointmentId != null ? result.appointmentId : "")
                .append("hospital", hospital)
                .append("doctor", doctor)
                .append("speciality", speciality)
                .append("date", date)
                .append("timeSlot", timeSlot)
                .append("queueNumber", result.queueNumber)
                .append("status", "pending");

        sendJson(exchange, 200, resp.toJson());
    }

    private void handleUserAppointments(HttpExchange exchange) throws IOException {
        if (isOptions(exchange)) {
            handleCorsPreflight(exchange);
            return;
        }
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendMethodNotAllowed(exchange);
            return;
        }

        String token = getBearerToken(exchange);
        AuthService.SessionData session = authService.validateSession(token, "user");
        if (session == null) {
            sendJson(exchange, 401, "{\"error\":\"Unauthorized\"}");
            return;
        }

        List<Document> appointments = appointmentService.getUserAppointments(session.username);

        String json = buildAppointmentsArrayJson(appointments);
        sendJson(exchange, 200, json);
    }

    private void handleAdminDashboard(HttpExchange exchange) throws IOException {
        if (isOptions(exchange)) {
            handleCorsPreflight(exchange);
            return;
        }
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendMethodNotAllowed(exchange);
            return;
        }

        String token = getBearerToken(exchange);
        AuthService.SessionData session = authService.validateSession(token, "admin");
        if (session == null) {
            sendJson(exchange, 401, "{\"error\":\"Unauthorized\"}");
            return;
        }

        if (!db.isConnected() || db.appointmentCollection == null) {
            // Graceful degradation: return empty dashboard
            String empty = "{\"appointments\":[],\"stats\":{\"totalAppointments\":0,\"todayAppointments\":0,\"activePatients\":0,\"avgWaitTime\":\"0 min\"}}";
            sendJson(exchange, 200, empty);
            return;
        }

        MongoCollection<Document> appointmentCollection = db.appointmentCollection;
        List<Document> appointments = new ArrayList<>();
        for (Document d : appointmentCollection.find()) {
            appointments.add(d);
        }

        String json = buildDashboardJson(appointments);
        sendJson(exchange, 200, json);
    }

    private void handleDoctorDashboard(HttpExchange exchange) throws IOException {
        if (isOptions(exchange)) {
            handleCorsPreflight(exchange);
            return;
        }
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendMethodNotAllowed(exchange);
            return;
        }

        String token = getBearerToken(exchange);
        // Doctors are stored as regular users in usersCollection, so validate as "user"
        AuthService.SessionData session = authService.validateSession(token, "user");
        if (session == null) {
            sendJson(exchange, 401, "{\"error\":\"Unauthorized\"}");
            return;
        }

        if (!db.isConnected() || db.appointmentCollection == null) {
            String empty = "{\"appointments\":[],\"stats\":{\"totalAppointments\":0,\"todayAppointments\":0,\"activePatients\":0,\"avgWaitTime\":\"0 min\"}}";
            sendJson(exchange, 200, empty);
            return;
        }

        MongoCollection<Document> appointmentCollection = db.appointmentCollection;

        // For simplicity, show all appointments; could be filtered by doctor later
        List<Document> appointments = new ArrayList<>();
        for (Document d : appointmentCollection.find()) {
            appointments.add(d);
        }

        String json = buildDashboardJson(appointments);
        sendJson(exchange, 200, json);
    }

    private void handleAppointmentStatus(HttpExchange exchange) throws IOException {
        if (isOptions(exchange)) {
            handleCorsPreflight(exchange);
            return;
        }
        if (!"PUT".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendMethodNotAllowed(exchange);
            return;
        }

        String path = exchange.getRequestURI().getPath();
        // Expected: /admin/appointment/{id}/status
        String[] parts = path.split("/");
        if (parts.length < 5 || !"admin".equals(parts[1]) || !"appointment".equals(parts[2]) || !"status".equals(parts[4])) {
            sendJson(exchange, 404, "{\"error\":\"Not found\"}");
            return;
        }
        String id = parts[3];

        String token = getBearerToken(exchange);
        // Allow both admin and doctor roles to update
        AuthService.SessionData session = authService.validateSession(token, "admin");
        if (session == null) {
            session = authService.validateSession(token, "user");
        }
        if (session == null) {
            sendJson(exchange, 401, "{\"error\":\"Unauthorized\"}");
            return;
        }

        if (!db.isConnected() || db.appointmentCollection == null) {
            sendJson(exchange, 503, "{\"error\":\"Database not available\"}");
            return;
        }

        String body = readRequestBody(exchange);
        String status = extractJsonValue(body, "status");
        if (status == null) {
            sendJson(exchange, 400, "{\"error\":\"Missing status\"}");
            return;
        }

        MongoCollection<Document> appointmentCollection = db.appointmentCollection;
        Document query;
        try {
            query = new Document("_id", new org.bson.types.ObjectId(id));
        } catch (Exception e) {
            sendJson(exchange, 400, "{\"error\":\"Invalid appointment id\"}");
            return;
        }

        Document update = new Document("$set", new Document("status", status));
        var result = appointmentCollection.updateOne(query, update);
        if (result.getMatchedCount() == 0) {
            sendJson(exchange, 404, "{\"error\":\"Appointment not found\"}");
            return;
        }

        Document updated = appointmentCollection.find(query).first();
        if (updated == null) {
            sendJson(exchange, 500, "{\"error\":\"Failed to load updated appointment\"}");
            return;
        }

        Document apiDoc = mapAppointmentToApi(updated);
        sendJson(exchange, 200, apiDoc.toJson());
    }

    // ===== Helper methods =====

    private boolean isOptions(HttpExchange exchange) {
        return "OPTIONS".equalsIgnoreCase(exchange.getRequestMethod());
    }

    private void handleCorsPreflight(HttpExchange exchange) throws IOException {
        setCorsHeaders(exchange);
        exchange.sendResponseHeaders(204, -1);
        exchange.close();
    }

    private void setCorsHeaders(HttpExchange exchange) {
        var headers = exchange.getResponseHeaders();
        headers.set("Access-Control-Allow-Origin", "*");
        headers.set("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS");
        headers.set("Access-Control-Allow-Headers", "Content-Type, Authorization");
        headers.set("Access-Control-Max-Age", "86400");
    }

    private void sendJson(HttpExchange exchange, int statusCode, String json) throws IOException {
        setCorsHeaders(exchange);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private void sendMethodNotAllowed(HttpExchange exchange) throws IOException {
        sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
    }

    private String readRequestBody(HttpExchange exchange) throws IOException {
        InputStream is = exchange.getRequestBody();
        BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            sb.append(line);
        }
        return sb.toString();
    }

    private Map<String, String> parseQueryString(String query) {
        Map<String, String> result = new HashMap<>();
        if (query == null || query.isEmpty()) {
            return result;
        }
        String[] pairs = query.split("&");
        for (String pair : pairs) {
            String[] keyValue = pair.split("=", 2);
            if (keyValue.length == 2) {
                try {
                    String key = URLDecoder.decode(keyValue[0], StandardCharsets.UTF_8);
                    String value = URLDecoder.decode(keyValue[1], StandardCharsets.UTF_8);
                    result.put(key, value);
                } catch (Exception ignored) {
                }
            }
        }
        return result;
    }

    private String getBearerToken(HttpExchange exchange) {
        String authHeader = exchange.getRequestHeaders().getFirst("Authorization");
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            return authHeader.substring("Bearer ".length()).trim();
        }
        return null;
    }

    private String extractJsonValue(String json, String key) {
        if (json == null || key == null) return null;
        try {
            String searchKey = "\"" + key + "\"";
            int keyIndex = json.indexOf(searchKey);
            if (keyIndex == -1) return null;

            int colonIndex = json.indexOf(":", keyIndex + searchKey.length());
            if (colonIndex == -1) return null;

            int valueStartQuote = json.indexOf("\"", colonIndex + 1);
            if (valueStartQuote == -1) return null;

            int valueEndQuote = json.indexOf("\"", valueStartQuote + 1);
            if (valueEndQuote == -1) return null;

            return json.substring(valueStartQuote + 1, valueEndQuote);
        } catch (Exception e) {
            return null;
        }
    }

    private String escapeJson(String text) {
        if (text == null) return "";
        return text.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }

    private String buildAppointmentsArrayJson(List<Document> appointments) {
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < appointments.size(); i++) {
            if (i > 0) json.append(",");
            Document doc = appointments.get(i);
            Document apiDoc = mapAppointmentToApi(doc);
            json.append(apiDoc.toJson());
        }
        json.append("]");
        return json.toString();
    }

    private String buildDashboardJson(List<Document> appointments) {
        int total = appointments.size();
        int todayCount = 0;
        int active = 0;
        String today = LocalDate.now().format(DateTimeFormatter.ISO_DATE);

        for (Document appt : appointments) {
            String date = appt.getString("appointment_date");
            String status = appt.getString("status");
            if (today.equals(date)) {
                todayCount++;
            }
            if (status == null || (!"completed".equalsIgnoreCase(status) && !"cancelled".equalsIgnoreCase(status))) {
                active++;
            }
        }

        // Basic average wait time placeholder; real system could compute from queue model
        String avgWaitTime = total > 0 ? "15 min" : "0 min";

        List<Document> apiAppointments = new ArrayList<>();
        for (Document appt : appointments) {
            apiAppointments.add(mapAppointmentToApi(appt));
        }

        Document stats = new Document("totalAppointments", total)
                .append("todayAppointments", todayCount)
                .append("activePatients", active)
                .append("avgWaitTime", avgWaitTime);

        Document outer = new Document("appointments", apiAppointments)
                .append("stats", stats);

        return outer.toJson();
    }

    private Document mapAppointmentToApi(Document appointment) {
        String id = "";
        try {
            if (appointment.getObjectId("_id") != null) {
                id = appointment.getObjectId("_id").toHexString();
            }
        } catch (Exception ignored) {
        }

        String hospital = appointment.getString("hospital_name");
        String doctor = appointment.getString("appointed_doc");
        String speciality = appointment.getString("speciality");
        String date = appointment.getString("appointment_date");
        String timeSlot = appointment.getString("time_slot");
        Object queueObj = appointment.get("queue_number");
        int queueNumber = 0;
        if (queueObj instanceof Number) {
            queueNumber = ((Number) queueObj).intValue();
        }

        String status = appointment.getString("status");
        if (status == null || status.isEmpty()) {
            status = "pending";
        }

        String patientName = appointment.getString("name");
        String patientEmail = appointment.getString("email");

        // Core appointment fields used across patient/doctor/admin views
        return new Document("id", id)
                .append("hospital", hospital != null ? hospital : "")
                .append("doctor", doctor != null ? doctor : "")
                .append("speciality", speciality != null ? speciality : "")
                .append("date", date != null ? date : "")
                .append("timeSlot", timeSlot != null ? timeSlot : "")
                .append("queueNumber", queueNumber)
                .append("status", status.toLowerCase())
                // Extra fields used in doctor/admin dashboards
                .append("patientName", patientName != null ? patientName : "")
                .append("patientEmail", patientEmail != null ? patientEmail : "");
    }
}
