package com.echoflow.app.store

internal sealed class StorageException(message: String) : Exception(message) {
    class ReadFailed : StorageException("Saved data couldn't be read. Its files have been kept.")
    class InvalidRecord : StorageException("This saved record couldn't be read. Its file has been kept.")
    class WriteFailed : StorageException("Changes couldn't be saved. Existing saved data has been kept.")
    class InvalidIdentifier : StorageException("The saved record identifier is invalid.")
}
