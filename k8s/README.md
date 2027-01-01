# Kubernetes configuration

The application reads its environment-specific configuration from environment
variables (see `src/main/resources/application.properties`):

| Variable | Required | Default | Purpose |
|---|---|---|---|
| `DB_PASSWORD` | Yes | none | MySQL password. The app fails to start without it. |
| `DB_URL` | No | `jdbc:mysql://mysql-server:3306/trading_db?...` | MySQL JDBC URL |
| `DB_USERNAME` | No | `root` | MySQL username |
| `KAFKA_BOOTSTRAP_SERVERS` | No | `kafka-broker:9092` | Kafka bootstrap servers |
| `OLLAMA_URLS` | No | `http://localhost:11434` | Comma-separated Ollama base URLs |
| `PDF_MD_SERVICE_URL` | No | `http://pdf-md-service:8085/convert` | PDF-to-Markdown service endpoint |

## 1. Create the Secret (do not commit the real password)

A database password was previously committed to this repository, so rotate it
first: change the MySQL password, then store the **new** password only in a
Kubernetes Secret.

```bash
kubectl create secret generic trade-screener-secrets \
  --namespace <your-namespace> \
  --from-literal=DB_PASSWORD='<new-password>'
```

`secret.example.yaml` shows the expected shape, but do not commit a copy
containing a real value: Kubernetes Secrets are base64-encoded, not encrypted.

## 2. Apply the ConfigMap and Deployment

Edit `configmap.yaml` (especially `OLLAMA_URLS`) and `deployment.yaml`
(image, replicas, resources) for your cluster, then:

```bash
kubectl apply -f k8s/configmap.yaml -n <your-namespace>
kubectl apply -f k8s/deployment.yaml -n <your-namespace>
kubectl rollout status deployment/trade-screener -n <your-namespace>
```

The Deployment loads all variables with `envFrom` from the ConfigMap
(`trade-screener-config`) and the Secret (`trade-screener-secrets`).

## 3. Updating values later

Environment variables are read when the pod starts, so after changing the
Secret or ConfigMap, restart the pods:

```bash
kubectl rollout restart deployment/trade-screener -n <your-namespace>
```

## Local development

In IntelliJ IDEA, set the same variables in your Run Configuration's
"Environment variables" field, for example:

```text
DB_PASSWORD=<local-password>;OLLAMA_URLS=http://localhost:11434
```

Or export them in your shell before running `./mvnw spring-boot:run`.
Never commit a local `.env` file with real values (it is git-ignored).
