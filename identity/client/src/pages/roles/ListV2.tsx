/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import { FC, useMemo } from "react";
import { Pencil, Trash2 } from "@camunda/design-system/icons";
import { useNavigate } from "react-router-dom";
import { useQuery } from "@tanstack/react-query";
import useTranslate from "src/utility/localization";
import { useClampPageNumber, usePagination } from "src/utility/api";
import { roleQueries } from "src/utility/api/roles/queries";
import Page, { PageHeader } from "src/components/layoutV2/Page";
import EntityList from "src/components/entityListV2";
import { TranslatedErrorInlineNotification } from "src/components/notificationsV2/InlineNotification";
import useModal, { useEntityModal } from "src/components/modalV2/useModal";
import AddModal from "src/pages/roles/modalsV2/AddModal";
import DeleteModal from "src/pages/roles/modalsV2/DeleteModal";
import EditModal from "src/pages/roles/modalsV2/EditModal";
import PageEmptyState from "src/components/layoutV2/PageEmptyState";
import { useListPollingReload } from "src/utility/hooks/useListPollingReload";
import type { Role } from "@camunda/camunda-api-zod-schemas/8.10";

type ListProps = {
  defaultRoleIds: string[];
};

const addRoleId = <T extends { items: Role[] }>(data: T) => ({
  ...data,
  items: data.items.map((role) => ({ ...role, id: role.roleId })),
});

const List: FC<ListProps> = ({ defaultRoleIds }) => {
  const { t } = useTranslate("roles");
  const navigate = useNavigate();
  const noop = () => {};

  const { pageParams, page, search, ...paginationCallbacks } = usePagination();
  const {
    data: roles,
    isLoading: loading,
    isSuccess: success,
    isPlaceholderData,
    refetch: reload,
    isFetching,
  } = useQuery({
    ...roleQueries.search(pageParams),
    select: addRoleId,
  });

  const headers = useMemo(
    () => [
      { header: t("roleId"), key: "roleId" as const, isSortable: true },
      { header: t("roleName"), key: "name" as const, isSortable: true },
    ],
    [t],
  );

  const { startPolling } = useListPollingReload(
    reload,
    roles?.items ?? [],
    "roleId",
    roles?.page?.totalItems,
  );

  const [addRole, addRoleModal] = useModal(AddModal, () => startPolling(1));
  const [editRole, editRoleModal] = useEntityModal(EditModal, noop);
  const [deleteRole, deleteRoleModal] = useEntityModal(DeleteModal, () =>
    startPolling(-1),
  );

  const showDetails = ({ roleId }: Role) => navigate(roleId);

  useClampPageNumber(
    page,
    paginationCallbacks.setPageNumber,
    roles?.page?.totalItems,
    isFetching,
  );

  const shouldShowEmptyState =
    success && !isPlaceholderData && !search && !roles?.page?.totalItems;

  const pageHeader = (
    <PageHeader
      title={t("roles")}
      linkText={t("roles").toLowerCase()}
      docsLinkPath="/components/admin/role/"
      shouldShowDocumentationLink={!shouldShowEmptyState}
    />
  );

  if (shouldShowEmptyState) {
    return (
      <Page>
        {pageHeader}
        <PageEmptyState
          resourceTypeTranslationKey={"role"}
          docsLinkPath="/components/admin/role/"
          handleClick={addRole}
        />
        {addRoleModal}
      </Page>
    );
  }

  return (
    <Page>
      {pageHeader}
      <EntityList
        data={roles?.items ?? []}
        headers={headers}
        onEntityClick={showDetails}
        addEntityLabel={t("createRole")}
        onAddEntity={addRole}
        loading={loading || (isPlaceholderData && !roles?.page?.totalItems)}
        menuItems={[
          {
            label: t("editRole"),
            icon: Pencil,
            onClick: editRole,
            disabled: ({ roleId }: Role) => defaultRoleIds.includes(roleId),
          },
          {
            label: t("delete"),
            icon: Trash2,
            isDangerous: true,
            onClick: deleteRole,
            disabled: ({ roleId }: Role) => defaultRoleIds.includes(roleId),
          },
        ]}
        searchPlaceholder={t("searchByRoleId")}
        searchKey="roleId"
        page={{ ...page, ...roles?.page }}
        {...paginationCallbacks}
      />
      {!loading && !success && (
        <TranslatedErrorInlineNotification
          title={t("rolesCouldNotLoad")}
          actionButton={{
            label: t("retry"),
            onClick: () => {
              void reload();
            },
          }}
        />
      )}
      {addRoleModal}
      {editRoleModal}
      {deleteRoleModal}
    </Page>
  );
};

export default List;
