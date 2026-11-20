# Diagnóstico ARE Genesis

- Núcleo 0.1.0
- Motor Wasmtime 51.0.0
- Perfil d972faecdb45d85a6d249152f9c8019d6173ff0b0522632ebbdb8df9b3f67883
- Entorno Android (simulado) / aarch64 (simulated)
- Componente activo f7ca67bca70b9e458a5d34b3c83146bd371908a07457bd91ba5f247c5441ee26

Las medianas comparan módulo y base dentro de la misma ejecución. Las simulaciones están identificadas por su adaptador o proveedor.

| Experimento | Proveedor | Resultado | Base (ns) | Candidato (ns) | Motivo |
| --- | --- | --- | ---: | ---: | --- |
| 1 | mock | accepted | 42687 | 13812 | La salida fue exacta. Se alcanzó el umbral de latencia y de combustible. |

## Métricas del núcleo

- RSS del proceso en la consulta: 24039424 bytes
- CPU acumulada: 78 ms
- Tiempo de arranque y recuperación: 44 ms
