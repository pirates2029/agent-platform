# Agent Platform — Phase 1 (Core Chat + Streaming UI)

Phase 1 implements the streaming chat foundation from `agent-design.md`:
- **Backend (`backend-agent/`)**: Spring Boot 4.2 + Java 21 + Spring WebFlux SSE (`POST /api/chat/stream`) + Spring AI 2.1 `ChatClient` + `JdbcChatMemoryRepository` (PostgreSQL or H2).
- **Frontend (`frontend-ui/`)**: React + TypeScript + Vite + Tailwind consuming typed SSE events (`STEP_STATUS`, `TOKEN`, `DONE`, `ERROR`) with conversation persistence.

## Prerequisites
- Java 21+ and Maven 3.9+
- Node.js 20+ and npm
- Docker (for PostgreSQL), or use the `local` Spring profile for in-memory H2
- A Gemini API key (`GEMINI_API_KEY`) from Google AI Studio

## Running Locally

### 1. Start PostgreSQL (recommended)
```bash
cd agent-platform
docker compose up -d
```

### 2. Start the Spring Boot Backend
```bash
cd agent-platform/backend-agent
export GEMINI_API_KEY=your-gemini-api-key
mvn spring-boot:run
```
*(No Docker? Run with the in-memory H2 profile: `mvn spring-boot:run -Dspring-boot.run.profiles=local`)*

Run backend unit tests:
```bash
mvn test
```

### 3. Start the React UI
```bash
cd agent-platform/frontend-ui
npm install
npm run dev
```
Open `http://localhost:5173`.
