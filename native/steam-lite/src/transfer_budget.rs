//! Memory bounds for future streaming downloads.
//! No Steam download/authentication is implemented in phase 0.

/// Maximum payload retained by one future downloader buffer (2 MiB).
pub const MAX_CHUNK_BYTES: usize = 2 * 1024 * 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BudgetError {
    ChunkTooLarge,
}

#[derive(Default)]
pub struct BoundedChunk {
    bytes: Vec<u8>,
}

impl BoundedChunk {
    pub fn replace(&mut self, incoming: &[u8]) -> Result<(), BudgetError> {
        if incoming.len() > MAX_CHUNK_BYTES {
            return Err(BudgetError::ChunkTooLarge);
        }
        self.bytes.clear();
        self.bytes.extend_from_slice(incoming);
        Ok(())
    }

    pub fn as_slice(&self) -> &[u8] {
        &self.bytes
    }

    pub fn clear(&mut self) {
        self.bytes.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn accepts_data_within_limit() {
        let mut buffer = BoundedChunk::default();
        buffer.replace(&[1, 2, 3]).unwrap();
        assert_eq!(buffer.as_slice(), &[1, 2, 3]);
        buffer.clear();
        assert!(buffer.as_slice().is_empty());
    }

    #[test]
    fn refuses_oversized_payload_without_mutating_existing_data() {
        let mut buffer = BoundedChunk::default();
        buffer.replace(&[7]).unwrap();
        assert_eq!(
            buffer.replace(&vec![0; MAX_CHUNK_BYTES + 1]),
            Err(BudgetError::ChunkTooLarge)
        );
        assert_eq!(buffer.as_slice(), &[7]);
    }
}
