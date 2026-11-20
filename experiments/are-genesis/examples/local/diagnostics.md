# Diagnóstico ARE Genesis

- Núcleo 0.1.0
- Motor Wasmtime 51.0.0
- Perfil f2c53e9648cd44b7b3d39a5b98321d8139331623c2904403c842921651f5f74e
- Entorno Windows / x86_64 (local)
- Componente activo f7ca67bca70b9e458a5d34b3c83146bd371908a07457bd91ba5f247c5441ee26

Las medianas comparan módulo y base dentro de la misma ejecución. Las simulaciones están identificadas por su adaptador o proveedor.

| Experimento | Proveedor | Resultado | Base (ns) | Candidato (ns) | Motivo |
| --- | --- | --- | ---: | ---: | --- |
| 1 | mock | accepted | 42312 | 13675 | La salida fue exacta. Se alcanzó el umbral de latencia y de combustible. |

## Métricas del núcleo

- RSS del proceso en la consulta: 27533312 bytes
- CPU acumulada: 93 ms
- Tiempo de arranque y recuperación: 45 ms
